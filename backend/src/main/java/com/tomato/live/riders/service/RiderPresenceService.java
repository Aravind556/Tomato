package com.tomato.live.riders.service;

import com.tomato.live.common.config.AppProperties;
import com.tomato.live.common.redis.RedisCircuitBreaker;
import com.tomato.live.common.redis.RedisUnavailableException;
import com.tomato.live.events.entity.OrderEventType;
import com.tomato.live.events.service.OrderEventLog;
import com.tomato.live.orders.repository.OrderRepository;
import com.tomato.live.riders.repository.LocationStore;
import com.tomato.live.riders.repository.LocationStore.SweptRider;
import com.tomato.live.riders.repository.RiderRepository;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.LongAdder;
import java.util.function.Function;
import java.util.function.Supplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Rider presence between Redis (liveness, hot) and Postgres ({@code riders.online}, what dispatch filters on).
 * CONTEXT.md D17: Postgres is written in batches only, never once per ping or per rider. D18: nothing here
 * runs while the Redis circuit breaker is OPEN, and nobody is marked offline during a recovery grace.
 * <ul>
 *   <li><b>Came-online flush</b> ({@link #flushCameOnline}): SPOP a batch of {@code riders:came_online}, ONE
 *       {@code UPDATE … SET online = true} per batch. On a DB failure the ids are put back. After commit, ids
 *       swept meanwhile are marked offline again.</li>
 *   <li><b>Offline sweep</b> ({@link #sweepOnce}): one Lua script atomically takes riders silent for longer
 *       than the offline window (an eval rider that never pinged: {@code never-pinged-offline-after} since its
 *       seed, D19) out of {@code riders:last_seen} / {@code riders:geo} / {@code riders:came_online}; then, in
 *       ONE transaction, ONE {@code UPDATE … SET online = false … RETURNING} and a {@code RIDER_WENT_OFFLINE}
 *       event per active order of the riders it actually flipped.</li>
 *   <li><b>Reconcile</b> ({@link #reconcileOnce}): fixes drift both ways in batches (a crash between SPOP and
 *       UPDATE, a failed sweep transaction, a Redis restart).</li>
 * </ul>
 * Multi-instance safe: SPOP and the sweep script hand each id to one instance; the UPDATEs are conditional
 * and idempotent. The {@code *Tick} methods are the scheduled entry points (with the breaker and grace gates);
 * the {@code *Once} methods do the work unconditionally (tests call them directly).
 */
@Service
public class RiderPresenceService {

    private static final Logger log = LoggerFactory.getLogger(RiderPresenceService.class);

    static final String DETECTED_BY_SWEEPER = "SWEEPER";
    static final String DETECTED_BY_RECONCILE = "RECONCILE";

    public enum TickOutcome {
        /** The work ran. */
        RAN,
        /** Reconcile ran the "came online" direction only (recovery grace). */
        RAN_ONLINE_DIRECTION_ONLY,
        /** Skipped: breaker OPEN / probe busy, or Redis failed during the run. */
        SKIPPED_REDIS_UNAVAILABLE,
        /** Skipped: within one offline window after a Redis recovery (D18). */
        SKIPPED_RECOVERY_GRACE,
        /** The run failed for another reason (logged). */
        FAILED
    }

    public record FlushResult(int popped, int updated, int statements) {
    }

    /** {@code neverPinged}: the swept eval riders that never pinged (D19), a subset of {@code swept}. */
    public record SweepResult(List<UUID> swept, int markedOffline, int offlineEvents, List<UUID> neverPinged) {
    }

    public record ReconcileResult(int markedOnline, int markedOffline, boolean offlineDirectionSkipped) {
    }

    /** Counters for {@code GET /api/admin/metrics}. */
    public record Metrics(long cameOnlineFlushed, long cameOnlineUpdates, long cameOnlineFlushFailures,
                          long sweptOffline, long riderWentOfflineEvents, long reconcileFixes) {
    }

    private final LocationStore store;
    private final RiderRepository riders;
    private final OrderRepository orders;
    private final OrderEventLog eventLog;
    private final TransactionTemplate tx;
    private final RedisCircuitBreaker breaker;
    private final int batchSize;
    /** Upper bound of SPOP / sweep rounds per tick ({@code app.riders.max-rounds-per-tick}). */
    private final int maxRoundsPerTick;
    private final Duration offlineWindow;
    /** D19: how long a never-pinged eval rider stays online; reported as its {@code offline_after_s}. */
    private final Duration neverPingedOfflineAfter;

    // one failure streak per scheduled task: a long DB outage logs one stack trace, not one per tick
    private final FailureStreak flushFailures = new FailureStreak("came_online_flush");
    private final FailureStreak sweepFailures = new FailureStreak("offline_sweep");
    private final FailureStreak reconcileFailures = new FailureStreak("presence_reconcile");

    private final LongAdder cameOnlineFlushed = new LongAdder();
    private final LongAdder cameOnlineUpdates = new LongAdder();
    private final LongAdder cameOnlineFlushFailures = new LongAdder();
    private final LongAdder sweptOffline = new LongAdder();
    private final LongAdder riderWentOfflineEvents = new LongAdder();
    private final LongAdder reconcileFixes = new LongAdder();

    public RiderPresenceService(LocationStore store, RiderRepository riders, OrderRepository orders,
                                OrderEventLog eventLog, TransactionTemplate tx, RedisCircuitBreaker breaker,
                                AppProperties properties) {
        this.store = store;
        this.riders = riders;
        this.orders = orders;
        this.eventLog = eventLog;
        this.tx = tx;
        this.breaker = breaker;
        this.batchSize = properties.riders().batchSize();
        this.maxRoundsPerTick = properties.riders().maxRoundsPerTick();
        this.offlineWindow = properties.dispatch().riderOffline();
        this.neverPingedOfflineAfter = properties.riders().neverPingedOfflineAfter();
    }

    // ------------------------------------------------------------------ scheduled entry points

    public TickOutcome flushTick() {
        try {
            flushCameOnline();
            flushFailures.succeeded();
            return TickOutcome.RAN;
        } catch (RedisUnavailableException e) {
            return TickOutcome.SKIPPED_REDIS_UNAVAILABLE;
        } catch (RuntimeException e) {
            flushFailures.failed(e);
            return TickOutcome.FAILED;
        }
    }

    public TickOutcome sweepTick() {
        try {
            breaker.observeRunId(store.runId());
            if (breaker.inRecoveryGrace(offlineWindow)) {
                return TickOutcome.SKIPPED_RECOVERY_GRACE;
            }
            sweepOnce();
            sweepFailures.succeeded();
            return TickOutcome.RAN;
        } catch (RedisUnavailableException e) {
            return TickOutcome.SKIPPED_REDIS_UNAVAILABLE;
        } catch (RuntimeException e) {
            sweepFailures.failed(e);
            return TickOutcome.FAILED;
        }
    }

    public TickOutcome reconcileTick() {
        try {
            breaker.observeRunId(store.runId());
            boolean grace = breaker.inRecoveryGrace(offlineWindow);
            reconcileOnce(!grace);
            reconcileFailures.succeeded();
            return grace ? TickOutcome.RAN_ONLINE_DIRECTION_ONLY : TickOutcome.RAN;
        } catch (RedisUnavailableException e) {
            return TickOutcome.SKIPPED_REDIS_UNAVAILABLE;
        } catch (RuntimeException e) {
            reconcileFailures.failed(e);
            return TickOutcome.FAILED;
        }
    }

    /**
     * Log throttling for one scheduled task during an outage (e.g. Postgres down: the flush fails every second).
     * The first failure of a streak is logged at ERROR with the stack trace; later failures of the same streak at
     * WARN without it, with {@code consecutive_failures=}; the first successful run after a streak logs one INFO
     * line. A tick skipped because Redis is unavailable (or in a recovery grace) neither ends nor extends a streak.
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
    }

    // ------------------------------------------------------------------ came online (D17)

    /**
     * Drains {@code riders:came_online} in batches of {@code batch-size}: one SPOP and ONE UPDATE per batch.
     * A DB failure puts the batch back (SADD) and rethrows; a Redis failure throws
     * {@link RedisUnavailableException}.
     */
    public FlushResult flushCameOnline() {
        int popped = 0;
        int updated = 0;
        int statements = 0;
        for (int round = 0; round < maxRoundsPerTick; round++) {
            List<String> raw = store.popCameOnline(batchSize);
            if (raw.isEmpty()) {
                break;
            }
            popped += raw.size();
            List<UUID> ids = parseIds(raw);
            if (!ids.isEmpty()) {
                int n;
                try {
                    n = inTx(() -> riders.markOnline(RiderRepository.uuidArray(ids)));
                } catch (RuntimeException e) {
                    cameOnlineFlushFailures.increment();
                    requeue(ids);
                    throw e;
                }
                statements++;
                updated += n;
                cameOnlineUpdates.increment();
                cameOnlineFlushed.add(n);
                undoIfSweptMeanwhile(ids);
            }
            if (raw.size() < batchSize) {
                break;
            }
        }
        if (popped > 0) {
            log.info("event=riders_came_online popped={} marked_online={} updates={}", popped, updated, statements);
        }
        return new FlushResult(popped, updated, statements);
    }

    /**
     * Post-commit re-check of a flushed batch. An id popped from {@code riders:came_online} can be swept before
     * the UPDATE above commits (sweep.lua cannot SREM an id that is already popped): the sweep's own UPDATE then
     * finds the rider still offline and does nothing, and this flush marks it online although it is no longer
     * in {@code riders:last_seen}. Checking liveness AFTER our commit closes that: if the sweep's Redis step ran
     * before this check, we see the rider gone and flip it back; if it ran after, its UPDATE runs after our
     * commit and flips it. A rider gets into {@code riders:came_online} only together with a
     * {@code riders:last_seen} entry (ping.lua), so "not live" here means "swept". Same conditional UPDATE and
     * event rules as the sweep; the payload has no {@code last_seen_at} (gone from Redis), like reconcile's.
     */
    private void undoIfSweptMeanwhile(List<UUID> flushed) {
        List<UUID> swept;
        try {
            Set<UUID> live = new HashSet<>(store.stillLive(flushed));
            swept = flushed.stream().filter(id -> !live.contains(id)).toList();
        } catch (RuntimeException e) {
            log.warn("event=came_online_recheck_skipped count={} type={} fallback=reconcile", flushed.size(),
                    e.getClass().getSimpleName());
            return;
        }
        if (!swept.isEmpty()) {
            int[] r = markOffline(unknownLastSeen(swept), DETECTED_BY_RECONCILE, riders::markOffline);
            log.info("event=came_online_undone_swept count={} marked_offline={}", swept.size(), r[0]);
        }
    }

    /** Riders already gone from Redis: no last-seen time, unknown whether they ever pinged. */
    private static Map<UUID, SweptRider> unknownLastSeen(List<UUID> riderIds) {
        Map<UUID, SweptRider> map = new LinkedHashMap<>();
        riderIds.forEach(id -> map.put(id, null));
        return map;
    }

    private void requeue(List<UUID> ids) {
        List<String> raw = ids.stream().map(UUID::toString).toList();
        try {
            store.requeueCameOnline(raw);
            log.warn("event=came_online_flush_db_failed requeued={}", raw.size());
        } catch (RuntimeException redisDown) {
            // Lost from the set, but the riders are still in riders:last_seen: reconcile marks them online.
            log.error("event=came_online_requeue_failed count={} fallback=reconcile", raw.size());
        }
    }

    // ------------------------------------------------------------------ offline sweep

    /**
     * Sweeps every rider silent for longer than the offline window (Redis clock), batch by batch. A never-pinged
     * eval rider is due only after {@code never-pinged-offline-after} since its seed (D19): its
     * {@code riders:last_seen} score is a shifted deadline, so the same range query handles it.
     */
    public SweepResult sweepOnce() {
        List<UUID> all = new ArrayList<>();
        List<UUID> neverPinged = new ArrayList<>();
        int marked = 0;
        int events = 0;
        long windowMs = offlineWindow.toMillis();
        for (int round = 0; round < maxRoundsPerTick; round++) {
            List<SweptRider> swept = store.sweep(windowMs, batchSize);
            if (swept.isEmpty()) {
                break;
            }
            Map<UUID, SweptRider> byRider = new LinkedHashMap<>();
            swept.forEach(s -> byRider.put(s.riderId(), s));
            int[] r = markOffline(byRider, DETECTED_BY_SWEEPER, riders::markOffline);
            all.addAll(byRider.keySet());
            swept.stream().filter(SweptRider::neverPinged).forEach(s -> neverPinged.add(s.riderId()));
            marked += r[0];
            events += r[1];
            sweptOffline.add(r[0]);
            if (swept.size() < batchSize) {
                break;
            }
        }
        if (!all.isEmpty()) {
            log.info("event=riders_swept_offline swept={} never_pinged={} marked_offline={} "
                    + "rider_went_offline_events={} offline_after_s={} never_pinged_offline_after_s={}", all.size(),
                    neverPinged.size(), marked, events, offlineWindow.toSeconds(), neverPingedOfflineAfter.toSeconds());
        }
        return new SweepResult(all, marked, events, neverPinged);
    }

    /**
     * In ONE transaction, in this order:
     * <ol>
     *   <li>lock the riders' active orders (ids from Redis, possibly stale) {@code FOR KEY SHARE}, sorted by id;
     *       unknown ids simply do not come back;</li>
     *   <li>ONE {@code UPDATE riders SET online = false … AND online RETURNING id} ({@code offlineUpdate});</li>
     *   <li>a {@code RIDER_WENT_OFFLINE} event per locked order of a rider that THIS statement flipped. A rider
     *       already flipped by a concurrent sweep / reconcile / other instance is not returned, so the transition
     *       is logged exactly once.</li>
     * </ol>
     * Why this cannot deadlock (lock order order → offer → rider, CONTEXT §5): every order lock is taken in
     * step 1, before any rider lock, in a deterministic (id) order. The event inserts of step 3 need KEY SHARE on
     * their order for the FK check, which this transaction already holds, so nothing on {@code orders} is
     * waited for after the rider locks. KEY SHARE conflicts only with {@code FOR UPDATE}, DELETE and key updates
     * of orders, which this app never does (status changes lock {@code FOR NO KEY UPDATE}, D9), so step 1 does
     * not wait on a status change; a status-change transaction (order, then offer, then rider) holding a rider
     * we need never waits on us for an order. The only remaining waits are rider rows, all taken by the single
     * UPDATE.
     * <p>
     * After commit, a rider that pinged again meanwhile is handed back to the came-online flush.
     * {@code sweptByRider} values are the sweep's facts per rider, or null when unknown (reconcile, flush undo).
     * Returns {riders marked offline, events written}.
     */
    private int[] markOffline(Map<UUID, SweptRider> sweptByRider, String detectedBy,
                              Function<String, List<UUID>> offlineUpdate) {
        List<UUID> riderIds = new ArrayList<>(sweptByRider.keySet());
        Map<UUID, List<UUID>> activeOrders = store.activeOrders(riderIds); // Redis read, before the transaction
        int[] result = inTx(() -> {
            Set<UUID> lockedOrders = Set.of();
            if (!activeOrders.isEmpty()) {
                Set<UUID> candidates = new HashSet<>(); // the SQL sorts (Postgres uuid order) before locking
                activeOrders.values().forEach(candidates::addAll);
                lockedOrders = new HashSet<>(orders.lockExistingForKeyShare(RiderRepository.uuidArray(candidates)));
            }
            List<UUID> flipped = offlineUpdate.apply(RiderRepository.uuidArray(riderIds));
            int written = 0;
            for (UUID riderId : flipped) {
                for (UUID orderId : activeOrders.getOrDefault(riderId, List.of())) {
                    if (lockedOrders.contains(orderId)) {
                        eventLog.append(orderId, OrderEventType.RIDER_WENT_OFFLINE,
                                offlinePayload(riderId, sweptByRider.get(riderId), detectedBy), null);
                        written++;
                    }
                }
            }
            return new int[] {flipped.size(), written};
        });
        riderWentOfflineEvents.add(result[1]);
        if (result[1] > 0) {
            log.info("event=rider_went_offline_logged riders_flipped={} events={} detected_by={}", result[0],
                    result[1], detectedBy);
        }
        try {
            store.markCameOnline(store.stillLive(riderIds));
        } catch (RuntimeException e) { // committed already; reconcile repairs a missed hand-back
            log.warn("event=offline_recheck_skipped count={} type={} fallback=reconcile", riderIds.size(),
                    e.getClass().getSimpleName());
        }
        return result;
    }

    /**
     * {@code RIDER_WENT_OFFLINE} payload (CONTEXT.md §3). From the sweep: {@code last_seen_at} = the last ping, or
     * for a never-pinged eval rider (D19) its seed time with {@code never_pinged: true} and
     * {@code offline_after_s} = the never-pinged window that applied to it. Without sweep facts (reconcile, flush
     * undo): {@code last_seen_at} and {@code never_pinged} are null (the rider is already gone from Redis).
     */
    private Map<String, Object> offlinePayload(UUID riderId, SweptRider swept, String detectedBy) {
        boolean neverPinged = swept != null && swept.neverPinged();
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("rider_id", riderId.toString());
        payload.put("last_seen_at", swept == null ? null : Instant.ofEpochMilli(swept.lastSeenMs()).toString());
        payload.put("offline_after_s", (neverPinged ? neverPingedOfflineAfter : offlineWindow).toSeconds());
        payload.put("never_pinged", swept == null ? null : neverPinged);
        payload.put("detected_by", detectedBy);
        return payload;
    }

    // ------------------------------------------------------------------ reconcile

    /**
     * Fixes drift in batches: in {@code riders:last_seen} but offline in Postgres → online; online in Postgres
     * but not in {@code riders:last_seen} → offline (only when {@code allowOffline}, i.e. outside a recovery
     * grace). Postgres is read BEFORE Redis, so a rider swept in between is seen as gone (correct) rather
     * than as live. The offline direction skips riders whose {@code last_seen_at} (written only when a rider
     * comes online) is within the last offline window, checked in the UPDATE on the DB clock: a rider that just
     * came online in Postgres may not be in Redis yet (eval commits its riders, then seeds Redis). Seeded
     * never-pinged riders (D19) are in {@code riders:last_seen} until the sweep takes them, so reconcile never
     * shortens their window.
     */
    public ReconcileResult reconcileOnce(boolean allowOffline) {
        Set<UUID> pgOnline = new HashSet<>(riders.findOnlineIds());
        Set<UUID> live = store.liveRiderIds();

        List<UUID> toOnline = live.stream().filter(id -> !pgOnline.contains(id)).sorted().toList();
        List<UUID> toOffline = pgOnline.stream().filter(id -> !live.contains(id)).sorted().toList();

        int on = 0;
        for (List<UUID> chunk : chunks(toOnline)) {
            on += inTx(() -> riders.markOnline(RiderRepository.uuidArray(chunk)));
        }
        int off = 0;
        if (allowOffline) {
            long quietMs = offlineWindow.toMillis();
            for (List<UUID> chunk : chunks(toOffline)) {
                off += markOffline(unknownLastSeen(chunk), DETECTED_BY_RECONCILE,
                        ids -> riders.markOfflineIfQuiet(ids, quietMs))[0];
            }
        }
        reconcileFixes.add(on + off);
        if (on + off > 0 || (!allowOffline && !toOffline.isEmpty())) {
            log.info("event=riders_reconciled marked_online={} marked_offline={} offline_skipped_grace={}", on, off,
                    allowOffline ? 0 : toOffline.size());
        }
        return new ReconcileResult(on, off, !allowOffline);
    }

    // ------------------------------------------------------------------ helpers

    public Metrics metrics() {
        return new Metrics(cameOnlineFlushed.sum(), cameOnlineUpdates.sum(), cameOnlineFlushFailures.sum(),
                sweptOffline.sum(), riderWentOfflineEvents.sum(), reconcileFixes.sum());
    }

    public Duration offlineWindow() {
        return offlineWindow;
    }

    private <T> T inTx(Supplier<T> work) {
        return tx.execute(status -> work.get());
    }

    private List<List<UUID>> chunks(List<UUID> ids) {
        List<List<UUID>> out = new ArrayList<>();
        for (int from = 0; from < ids.size(); from += batchSize) {
            out.add(ids.subList(from, Math.min(ids.size(), from + batchSize)));
        }
        return out;
    }

    private static List<UUID> parseIds(List<String> raw) {
        List<UUID> ids = new ArrayList<>(raw.size());
        for (String s : raw) {
            try {
                ids.add(UUID.fromString(s));
            } catch (IllegalArgumentException e) {
                log.warn("event=came_online_bad_member value_length={}", s == null ? 0 : s.length());
            }
        }
        return ids;
    }
}
