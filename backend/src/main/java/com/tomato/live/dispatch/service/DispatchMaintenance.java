package com.tomato.live.dispatch.service;

import com.tomato.live.common.config.AppProperties;
import com.tomato.live.common.redis.RedisCircuitBreaker;
import com.tomato.live.common.redis.RedisUnavailableException;
import com.tomato.live.dispatch.repository.DispatchQueue;
import com.tomato.live.dispatch.repository.DispatchQueue.PollResult;
import com.tomato.live.dispatch.repository.OfferRepository;
import com.tomato.live.dispatch.repository.OfferRepository.SettledOffer;
import com.tomato.live.events.entity.OrderEventType;
import com.tomato.live.events.service.OrderEventLog;
import com.tomato.live.orders.repository.OrderRepository;
import com.tomato.live.riders.repository.LocationStore;
import com.tomato.live.riders.repository.RiderRepository;
import com.tomato.live.riders.repository.RiderRepository.Reservations;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * The periodic dispatch tasks (scheduled by {@link DispatchWorkers}):
 * <ul>
 *   <li><b>Expiry sweeper</b> (1 s, {@link #expireOnce}): ONE transaction per batch expires PENDING offers past
 *       {@code expires_at} (DB clock, {@code SKIP LOCKED}), gives the riders' reserved slots back and writes
 *       {@code OFFER_EXPIRED} per offer. After the transaction (connection back in the pool) the whole batch of
 *       orders is re-enqueued with ONE script call, or not at all while the Redis breaker is not CLOSED (one WARN per
 *       batch; the reconciler re-enqueues them later). Postgres only otherwise: it keeps running during a Redis
 *       outage.</li>
 *   <li><b>Delayed-retry poller</b> (1 s, {@link #pollDelayedOnce}): moves due retries from {@code dispatch:delayed}
 *       to the stream (one atomic script) and samples the queue sizes for the metrics.</li>
 *   <li><b>Reconciler</b> (5 s, {@link #reconcileOnce}): the outbox (D13). A READY order without a rider and without
 *       a PENDING offer whose last activity ({@code updated_at}) is older than {@code reconcile-min-age} may have lost
 *       its job (a failed after-commit XADD, a crash, a Redis flush, a dead-lettered poison job). One script per
 *       batch re-enqueues it unless a retry is waiting in {@code dispatch:delayed} or a job was XADDed for it within
 *       reconcile-min-age (marker {@code dispatch:enqueued:{id}}, set with every XADD): at most one job per order per
 *       reconcile-min-age, even while an older entry still sits unacked in a PEL.</li>
 *   <li><b>{@code rider:{id}:orders} repair</b> ({@code rider-orders-repair-interval}, 60 s,
 *       {@link #repairRiderOrdersOnce}): the set is written after commit (SADD on accept, SREM on DELIVERED /
 *       CANCELLED) and a failed write has no other repair path. Pages through the riders (keyset, cursor kept
 *       between ticks), reads each page's sets (one pipeline) THEN the orders they hold in Postgres, and fixes the
 *       difference in one pipeline: SADD orders READY / PICKED_UP with that {@code rider_id} that are missing, SREM
 *       members the rider does not hold. Redis-only side effects. Reading Redis before Postgres means a concurrent
 *       accept / delivery can never make it remove a member that should stay; the only race left is a delivery
 *       committing between the Postgres read and the pipeline (a few ms), which re-adds a stale member that the next
 *       pass removes.</li>
 * </ul>
 * The {@code *Tick} methods are the scheduled entry points: they gate on the Redis breaker (only the Redis tasks)
 * and log failures once per streak.
 */
@Service
public class DispatchMaintenance {

    private static final Logger log = LoggerFactory.getLogger(DispatchMaintenance.class);

    /** What a tick did (tests). */
    public enum TickOutcome {
        RAN, SKIPPED_REDIS_UNAVAILABLE, FAILED
    }

    /** One expiry batch: offers expired and the orders to re-enqueue (after the transaction). */
    public record ExpiryResult(int expired, int orders) {
    }

    /** One page of the {@code rider:{id}:orders} repair; {@code wrapped}: the end of the riders table was reached. */
    public record RepairResult(int ridersScanned, long added, long removed, boolean wrapped) {
    }

    private record ExpiredBatch(int expired, Set<UUID> orderIds) {
    }

    private static final UUID FIRST_ID = new UUID(0, 0);

    private final OfferRepository offers;
    private final RiderRepository riders;
    private final OrderRepository orders;
    private final OrderEventLog eventLog;
    private final DispatchQueue queue;
    private final DispatchEnqueuer enqueuer;
    private final LocationStore locations;
    private final RedisCircuitBreaker breaker;
    private final TransactionTemplate tx;
    private final DispatchMetrics metrics;
    private final AppProperties.Dispatch config;
    private final FailureStreak expiryFailures = new FailureStreak("offer_expiry_sweep");
    private final FailureStreak pollFailures = new FailureStreak("dispatch_delayed_poll");
    private final FailureStreak reconcileFailures = new FailureStreak("dispatch_reconcile");
    private final FailureStreak repairFailures = new FailureStreak("rider_orders_repair");
    /** Keyset cursor of the repair (last rider id of the previous page); one repair thread per process. */
    private volatile UUID repairCursor = FIRST_ID;

    public DispatchMaintenance(OfferRepository offers, RiderRepository riders, OrderRepository orders,
                               OrderEventLog eventLog, DispatchQueue queue, DispatchEnqueuer enqueuer,
                               LocationStore locations, RedisCircuitBreaker breaker, TransactionTemplate tx,
                               DispatchMetrics metrics, AppProperties properties) {
        this.offers = offers;
        this.riders = riders;
        this.orders = orders;
        this.eventLog = eventLog;
        this.queue = queue;
        this.enqueuer = enqueuer;
        this.locations = locations;
        this.breaker = breaker;
        this.tx = tx;
        this.metrics = metrics;
        this.config = properties.dispatch();
    }

    // ------------------------------------------------------------------ scheduled entry points

    /** Expiry runs whatever the Redis breaker says (Postgres only; re-enqueue failures fall back to the reconciler). */
    public TickOutcome expiryTick() {
        try {
            // drain a backlog in full batches, bounded so one tick cannot run forever
            for (int round = 0; round < config.maxBatchesPerTick(); round++) {
                if (expireOnce().expired() < config.expiryBatchSize()) {
                    break;
                }
            }
            expiryFailures.succeeded();
            return TickOutcome.RAN;
        } catch (RuntimeException e) {
            expiryFailures.failed(e);
            return TickOutcome.FAILED;
        }
    }

    public TickOutcome pollTick() {
        if (breaker.state() == RedisCircuitBreaker.State.OPEN) {
            return TickOutcome.SKIPPED_REDIS_UNAVAILABLE;
        }
        try {
            pollDelayedOnce();
            pollFailures.succeeded();
            return TickOutcome.RAN;
        } catch (RedisUnavailableException e) {
            return TickOutcome.SKIPPED_REDIS_UNAVAILABLE;
        } catch (RuntimeException e) {
            pollFailures.failed(e);
            return TickOutcome.FAILED;
        }
    }

    public TickOutcome reconcileTick() {
        if (breaker.state() == RedisCircuitBreaker.State.OPEN) {
            return TickOutcome.SKIPPED_REDIS_UNAVAILABLE;
        }
        try {
            reconcileOnce();
            reconcileFailures.succeeded();
            return TickOutcome.RAN;
        } catch (RedisUnavailableException e) {
            return TickOutcome.SKIPPED_REDIS_UNAVAILABLE;
        } catch (RuntimeException e) {
            reconcileFailures.failed(e);
            return TickOutcome.FAILED;
        }
    }

    /**
     * Repairs up to {@code max-batches-per-tick} pages of riders (or until the end of the table: one full pass per
     * tick for up to max-batches-per-tick x reconcile-batch-size riders); later ticks continue from the cursor.
     * Skipped while the breaker is not CLOSED (the fixes are Redis writes). One INFO line per tick that changed
     * something.
     */
    public TickOutcome riderOrdersRepairTick() {
        if (breaker.state() != RedisCircuitBreaker.State.CLOSED) {
            return TickOutcome.SKIPPED_REDIS_UNAVAILABLE;
        }
        try {
            int scanned = 0;
            long added = 0;
            long removed = 0;
            for (int page = 0; page < config.maxBatchesPerTick(); page++) {
                RepairResult r = repairRiderOrdersOnce();
                scanned += r.ridersScanned();
                added += r.added();
                removed += r.removed();
                if (r.wrapped()) {
                    break;
                }
            }
            if (added + removed > 0) {
                log.info("event=rider_orders_repaired added={} removed={} riders_scanned={}", added, removed, scanned);
            } else {
                log.debug("event=rider_orders_repair_clean riders_scanned={}", scanned);
            }
            repairFailures.succeeded();
            return TickOutcome.RAN;
        } catch (RedisUnavailableException e) {
            return TickOutcome.SKIPPED_REDIS_UNAVAILABLE;
        } catch (RuntimeException e) {
            repairFailures.failed(e);
            return TickOutcome.FAILED;
        }
    }

    // ------------------------------------------------------------------ expiry

    /**
     * One batch in one transaction. Locks: offers (the expiring UPDATE, {@code SKIP LOCKED}) → riders (id order).
     * No order lock: an accept holding the order lock and the offer row is skipped by {@code SKIP LOCKED}; the
     * {@code order_events} inserts only take KEY SHARE on the orders, which never waits for {@code FOR NO KEY UPDATE}.
     */
    public ExpiryResult expireOnce() {
        ExpiredBatch batch = Objects.requireNonNull(tx.execute(status -> expireBatchInTx()));
        if (batch.expired() > 0) {
            // after execute: committed AND the JDBC connection is back in the pool (see AfterCommit); one call
            enqueuer.enqueueAfterCommit(batch.orderIds(), DispatchQueue.Trigger.OFFER_EXPIRED);
            metrics.offersExpired(batch.expired());
        }
        return new ExpiryResult(batch.expired(), batch.orderIds().size());
    }

    private ExpiredBatch expireBatchInTx() {
        List<SettledOffer> expired = offers.expireDue(config.expiryBatchSize());
        if (expired.isEmpty()) {
            return new ExpiredBatch(0, Set.of());
        }
        List<UUID> riderIdsWithRepeats = new ArrayList<>(expired.size());
        Map<UUID, Integer> wanted = new HashMap<>();
        for (SettledOffer o : expired) {
            riderIdsWithRepeats.add(o.getRiderId());
            wanted.merge(o.getRiderId(), 1, Integer::sum);
        }
        List<Reservations> locked = riders.lockReservations(RiderRepository.uuidArray(wanted.keySet()));
        for (Reservations r : locked) {
            int want = wanted.getOrDefault(r.getId(), 0);
            if (r.getPendingOffers() < want) {
                log.warn("event=offer_release_mismatch rider_id={} counter=pending_offers have={} release={}",
                        r.getId(), r.getPendingOffers(), want);
            }
        }
        riders.releaseReservations(RiderRepository.uuidArray(riderIdsWithRepeats));

        Set<UUID> orderIds = new LinkedHashSet<>();
        for (SettledOffer o : expired) {
            Map<String, Object> payload = new LinkedHashMap<>();
            payload.put("offer_id", o.getId());
            payload.put("rider_id", o.getRiderId());
            payload.put("expired_at", Instant.ofEpochMilli(o.getExpiresAtMs()).toString());
            eventLog.append(o.getOrderId(), OrderEventType.OFFER_EXPIRED, payload, null);
            orderIds.add(o.getOrderId());
            log.info("event=offer_expired order_id={} offer_id={} rider_id={}", o.getOrderId(), o.getId(),
                    o.getRiderId());
        }
        return new ExpiredBatch(expired.size(), orderIds);
    }

    // ------------------------------------------------------------------ delayed retries

    public PollResult pollDelayedOnce() {
        PollResult result = queue.moveDue(config.expiryBatchSize());
        metrics.polled(result);
        if (result.moved() > 0) {
            log.debug("event=dispatch_retries_moved moved={} stream_length={}", result.moved(), result.streamLength());
        }
        return result;
    }

    // ------------------------------------------------------------------ reconciler (outbox)

    /** Returns how many orders were re-enqueued. */
    public int reconcileOnce() {
        List<UUID> backlog = orders.findDispatchBacklog(config.reconcileMinAge().toMillis(),
                config.reconcileBatchSize());
        if (backlog.isEmpty()) {
            return 0;
        }
        DispatchQueue.ReconcileResult r = queue.reconcile(backlog);
        if (r.enqueued() > 0) {
            metrics.reconciled((int) r.enqueued());
            log.info("event=dispatch_reconciled enqueued={} backlog={} already_scheduled={} recently_enqueued={}",
                    r.enqueued(), backlog.size(), r.scheduled(), r.recent());
        }
        return (int) r.enqueued();
    }

    // ------------------------------------------------------------------ rider:{id}:orders repair

    /** One page of riders after the cursor (see class doc). Throws when Redis or Postgres is unavailable. */
    public RepairResult repairRiderOrdersOnce() {
        int pageSize = config.reconcileBatchSize();
        List<UUID> page = riders.findIdsAfter(repairCursor, pageSize);
        if (page.isEmpty()) {
            repairCursor = FIRST_ID;
            return new RepairResult(0, 0, 0, true);
        }
        // Redis FIRST, then Postgres (see class doc)
        Map<UUID, List<UUID>> inRedis = locations.activeOrders(page);
        Map<UUID, Set<UUID>> held = new HashMap<>();
        for (OrderRepository.HeldOrder h : orders.findHeldByRiders(RiderRepository.uuidArray(page))) {
            held.computeIfAbsent(h.getRiderId(), k -> new HashSet<>()).add(h.getOrderId());
        }
        Map<UUID, List<UUID>> missing = new LinkedHashMap<>();
        Map<UUID, List<UUID>> stale = new LinkedHashMap<>();
        for (UUID rider : page) {
            Set<UUID> should = held.getOrDefault(rider, Set.of());
            List<UUID> has = inRedis.getOrDefault(rider, List.of());
            List<UUID> add = should.stream().filter(o -> !has.contains(o)).sorted().toList();
            List<UUID> remove = has.stream().filter(o -> !should.contains(o)).toList();
            if (!add.isEmpty()) {
                missing.put(rider, add);
            }
            if (!remove.isEmpty()) {
                stale.put(rider, remove);
            }
        }
        LocationStore.OrdersRepair fixed = locations.repairActiveOrders(missing, stale);
        boolean wrapped = page.size() < pageSize;
        repairCursor = wrapped ? FIRST_ID : page.getLast();
        if (fixed.added() + fixed.removed() > 0) {
            metrics.riderOrdersRepaired(fixed.added() + fixed.removed());
            log.debug("event=rider_orders_repair_page missing={} stale={}", missing, stale);
        }
        return new RepairResult(page.size(), fixed.added(), fixed.removed(), wrapped);
    }

    // ------------------------------------------------------------------ logging

    /**
     * Log throttling for one periodic task during an outage: the first failure of a streak at ERROR with the stack,
     * later ones at WARN with a count, one INFO on recovery (same pattern as the presence workers).
     */
    static final class FailureStreak {

        private final String task;
        private final AtomicInteger consecutive = new AtomicInteger();

        FailureStreak(String task) {
            this.task = task;
        }

        void failed(RuntimeException e) {
            int n = consecutive.incrementAndGet();
            if (n == 1) {
                log.error("event={}_failed type={} consecutive_failures=1", task, e.getClass().getName(), e);
            } else {
                log.warn("event={}_failed type={} consecutive_failures={} stack=logged_on_first_failure", task,
                        e.getClass().getName(), n);
            }
        }

        void succeeded() {
            int n = consecutive.getAndSet(0);
            if (n > 0) {
                log.info("event={}_recovered after_failures={}", task, n);
            }
        }

        int consecutive() {
            return consecutive.get();
        }
    }
}
