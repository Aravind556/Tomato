package com.tomato.live.dispatch.service;

import com.tomato.live.common.config.AppProperties;
import com.tomato.live.common.geo.Geo;
import com.tomato.live.dispatch.repository.OfferRepository;
import com.tomato.live.dispatch.service.CandidateSearch.Candidate;
import com.tomato.live.dispatch.service.CandidateSearch.Hit;
import com.tomato.live.dispatch.service.CandidateSearch.NoOfferReason;
import com.tomato.live.events.entity.OrderEventType;
import com.tomato.live.events.repository.OrderEventRepository;
import com.tomato.live.events.service.OrderEventLog;
import com.tomato.live.orders.entity.OrderStatus;
import com.tomato.live.orders.repository.OrderRepository;
import com.tomato.live.orders.repository.OrderRepository.DispatchContext;
import com.tomato.live.orders.repository.OrderRepository.LockedOrder;
import com.tomato.live.riders.repository.LocationStore;
import com.tomato.live.riders.repository.RiderRepository;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * One dispatch round for one order (PRD §3.5), run by the stream consumers for every job. Idempotent: a job for an
 * order that is no longer READY, already has a rider or already has a PENDING offer is obsolete (acknowledged,
 * nothing written), so duplicate jobs are harmless.
 * <ol>
 *   <li>Unlocked read of the order ({@code findDispatchContext}); obsolete → stop.</li>
 *   <li>{@link CandidateSearch}: GEOSEARCH radii, ONE SQL eligibility filter per batch of hits, "has pinged" from
 *       Redis, D19(b) ranking. No transaction and no lock is held during these Redis calls.</li>
 *   <li>Batching (step 7): one SQL read of the orders the candidates already carry; a rider whose trip fits this order
 *       ({@link BatchMatcher}) is ranked as if it were closer. In a surge cell that bonus doubles and one larger radius
 *       is searched last.</li>
 *   <li>For each ranked candidate (up to {@code max-offer-attempts}) one SHORT offer transaction: lock the order
 *       ({@code FOR NO KEY UPDATE}) → re-check READY / no rider / no PENDING offer → INSERT the PENDING offer
 *       ({@code expires_at = statement_timestamp() + offer-ttl}) → reserve the rider's slot with the conditional
 *       {@code UPDATE riders … WHERE online AND active_load + pending_offers < capacity} → bump
 *       {@code dispatch_attempt} → {@code DISPATCH_STARTED} (first round) and {@code OFFER_CREATED}. Lock order
 *       order → offer → rider. If the reservation hits 0 rows the rider filled up since the search: the transaction
 *       is rolled back (the INSERT with it) and the next candidate gets a NEW transaction. Why not one transaction
 *       with a savepoint per candidate: the order lock would be held across all attempts, savepoints through JPA
 *       need nested-transaction support of the JPA dialect, and a rollback here only costs one discarded INSERT.</li>
 *   <li>No offer: one retry transaction (same lock and re-check) bumps the attempt, writes
 *       {@code DISPATCH_RETRY_SCHEDULED} (throttled, see {@link #shouldLogRetry}); after that transaction returned
 *       (connection back in the pool) the next round is scheduled in {@code dispatch:delayed}.</li>
 * </ol>
 * Exceptions (DB or Redis unavailable, anything else) propagate: the consumer then does not acknowledge the job, so
 * it is redelivered / claimed later, and the reconciler re-enqueues the order (D14: delayed, never dropped).
 */
@Service
public class DispatchService {

    private static final Logger log = LoggerFactory.getLogger(DispatchService.class);

    /** What a handled job did. Every outcome is "handled": the consumer acknowledges it. */
    public enum Outcome {
        OFFERED, RETRY_SCHEDULED, OBSOLETE
    }

    private enum Attempt {
        CREATED, RIDER_UNAVAILABLE, OBSOLETE
    }

    private final OrderRepository orders;
    private final OfferRepository offers;
    private final RiderRepository riders;
    private final OrderEventRepository events;
    private final OrderEventLog eventLog;
    private final LocationStore locations;
    private final DispatchEnqueuer enqueuer;
    private final TransactionTemplate tx;
    private final DispatchMetrics metrics;
    private final AppProperties.Dispatch config;
    private final CandidateSearch.Settings searchSettings;
    private final CandidateSearch.Settings surgeSearchSettings;
    private final AppProperties.Batching batching;
    private final BatchMatcher batchMatcher;
    private final SurgeService surge;

    public DispatchService(OrderRepository orders, OfferRepository offers, RiderRepository riders,
                           OrderEventRepository events, OrderEventLog eventLog, LocationStore locations,
                           DispatchEnqueuer enqueuer, TransactionTemplate tx, DispatchMetrics metrics,
                           SurgeService surge, AppProperties properties) {
        this.orders = orders;
        this.offers = offers;
        this.riders = riders;
        this.events = events;
        this.eventLog = eventLog;
        this.locations = locations;
        this.enqueuer = enqueuer;
        this.tx = tx;
        this.metrics = metrics;
        this.config = properties.dispatch();
        this.searchSettings = searchSettings(config.radiiKm());
        this.surge = surge;
        this.batching = properties.batching();
        this.batchMatcher = new BatchMatcher(batching);
        List<Double> surgeRadii = new ArrayList<>(config.radiiKm());
        if (properties.surge().maxRadiusKm() > config.maxRadiusKm()) {
            surgeRadii.add(properties.surge().maxRadiusKm());
        }
        this.surgeSearchSettings = searchSettings(surgeRadii);
    }

    private CandidateSearch.Settings searchSettings(List<Double> radiiKm) {
        return new CandidateSearch.Settings(radiiKm, config.candidateCount(), config.maxCandidateCount(),
                config.unpingedFallbackAfter().toMillis());
    }

    /** One round for {@code orderId}. Throws when it could not complete (the job must then not be acknowledged). */
    public Outcome dispatch(UUID orderId) {
        Optional<DispatchContext> found = orders.findDispatchContext(orderId);
        if (found.isEmpty()) {
            log.info("event=dispatch_job_obsolete order_id={} reason=unknown_order", orderId);
            return Outcome.OBSOLETE;
        }
        DispatchContext order = found.get();
        String obsolete = obsoleteReason(order.getStatus(), order.getRiderId(), order.getHasPendingOffer());
        if (obsolete != null) {
            log.debug("event=dispatch_job_obsolete order_id={} reason={}", orderId, obsolete);
            return Outcome.OBSOLETE;
        }

        boolean hot = surge.isHot(order.getPickupLat(), order.getPickupLng());
        CandidateSearch.Settings settings = hot ? surgeSearchSettings : searchSettings;
        CandidateSearch.Result search = CandidateSearch.search(lookup(orderId, order), settings,
                order.getReadyForMs(), CandidateSearch.BY_DISTANCE);
        Map<UUID, UUID> batchWith = batches(order, search.ranked());
        double bonusM = hot ? 2 * batching.bonusM() : batching.bonusM();
        List<Candidate> ranked = batchWith.isEmpty() ? search.ranked() : CandidateSearch.rank(search.ranked(),
                c -> c.distanceM() - (batchWith.containsKey(c.riderId()) ? bonusM : 0));

        int tried = 0;
        for (Candidate candidate : ranked) {
            if (tried++ >= config.maxOfferAttempts()) {
                break;
            }
            Attempt attempt = Objects.requireNonNull(tx.execute(status -> {
                Attempt a = tryOffer(orderId, candidate, batchWith.get(candidate.riderId()));
                if (a == Attempt.RIDER_UNAVAILABLE) {
                    status.setRollbackOnly(); // discards the offer INSERT
                }
                return a;
            }));
            switch (attempt) {
                case CREATED -> {
                    metrics.offerMade(candidate.pinged());
                    return Outcome.OFFERED;
                }
                case OBSOLETE -> {
                    return Outcome.OBSOLETE;
                }
                case RIDER_UNAVAILABLE -> log.debug("event=dispatch_candidate_taken order_id={} rider_id={}", orderId,
                        candidate.riderId());
            }
        }

        NoOfferReason reason = search.found() ? NoOfferReason.ALL_RIDERS_FULL : search.reason();
        Duration delay = config.retryDelay();
        if (reason == NoOfferReason.UNPINGED_RIDERS_ONLY) {
            // come back exactly when never-pinged riders become candidates, if that is sooner (min-retry-delay)
            delay = Duration.ofMillis(Math.max(config.minRetryDelay().toMillis(),
                    Math.min(delay.toMillis(), search.fallbackInMs())));
        }
        Duration retryIn = delay;
        Outcome outcome = Objects.requireNonNull(tx.execute(status -> scheduleRetry(orderId, reason, retryIn,
                settings.radiiKm().getLast(), search.geoHits())));
        if (outcome == Outcome.RETRY_SCHEDULED) {
            // after execute: committed and the JDBC connection is back in the pool (AfterCommit class doc)
            enqueuer.scheduleRetryAfterCommit(orderId, retryIn);
            metrics.retryScheduled();
        }
        return outcome;
    }

    // ------------------------------------------------------------------ transactions

    /** One offer transaction (see class doc). {@code batchWith}: the carried order it joins, or null. */
    private Attempt tryOffer(UUID orderId, Candidate candidate, UUID batchWith) {
        if (!lockedAndStillWaiting(orderId)) {
            return Attempt.OBSOLETE;
        }
        int distanceM = (int) Math.round(candidate.distanceM());
        OfferRepository.NewOffer inserted = offers.insertPending(orderId, candidate.riderId(), distanceM,
                batchWith == null ? "" : batchWith.toString(), config.offerTtl().toMillis()).getFirst();
        UUID offerId = inserted.getId();
        if (riders.reserveOffer(candidate.riderId()) != 1) {
            return Attempt.RIDER_UNAVAILABLE;
        }
        int attempt = nextAttempt(orderId);
        long expiresAtMs = inserted.getExpiresAtMs();
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("offer_id", offerId);
        payload.put("rider_id", candidate.riderId());
        payload.put("attempt", attempt);
        payload.put("distance_m", distanceM);
        payload.put("batched", batchWith != null);
        if (batchWith != null) {
            payload.put("batch_with", batchWith);
        }
        payload.put("rider_pinged", candidate.pinged());
        payload.put("expires_at", Instant.ofEpochMilli(expiresAtMs).toString());
        eventLog.append(orderId, OrderEventType.OFFER_CREATED, payload, null);
        log.info("event=dispatch_offer_created order_id={} offer_id={} rider_id={} attempt={} distance_m={} "
                + "rider_pinged={} batch_with={}", orderId, offerId, candidate.riderId(), attempt, distanceM,
                candidate.pinged(), batchWith);
        return Attempt.CREATED;
    }

    /** The retry transaction: attempt + (throttled) event; the caller schedules the delayed retry after it. */
    private Outcome scheduleRetry(UUID orderId, NoOfferReason reason, Duration delay, double maxRadiusKm,
                                  int geoHits) {
        if (!lockedAndStillWaiting(orderId)) {
            return Outcome.OBSOLETE;
        }
        int attempt = nextAttempt(orderId);
        long retryInS = (delay.toMillis() + 999) / 1000;
        boolean logged = shouldLogRetry(orderId, reason);
        if (logged) {
            Map<String, Object> payload = new LinkedHashMap<>();
            payload.put("attempt", attempt);
            payload.put("reason", reason.name());
            payload.put("next_radius_km", maxRadiusKm);
            payload.put("retry_in_s", retryInS);
            eventLog.append(orderId, OrderEventType.DISPATCH_RETRY_SCHEDULED, payload, null);
        }
        log.info("event=dispatch_retry_scheduled order_id={} attempt={} reason={} retry_in_ms={} geo_hits={} "
                + "event_written={}", orderId, attempt, reason, delay.toMillis(), geoHits, logged);
        return Outcome.RETRY_SCHEDULED;
    }

    /** Locks the order (first lock: order → offer → rider) and re-checks that it still waits for an offer. */
    private boolean lockedAndStillWaiting(UUID orderId) {
        Optional<LockedOrder> locked = orders.lockForDispatch(orderId);
        if (locked.isEmpty()) {
            return false;
        }
        // separate statement AFTER the lock: it sees offers committed while this transaction waited for the lock
        boolean pending = offers.existsPendingForOrder(orderId);
        String obsolete = obsoleteReason(locked.get().getStatus(), locked.get().getRiderId(), pending);
        if (obsolete != null) {
            log.debug("event=dispatch_job_obsolete order_id={} reason={} under_lock=true", orderId, obsolete);
            return false;
        }
        return true;
    }

    /** Bumps {@code dispatch_attempt}; the first round of an order also writes {@code DISPATCH_STARTED}. */
    private int nextAttempt(UUID orderId) {
        int attempt = orders.bumpDispatchAttempt(orderId).getFirst(); // the order is locked and READY: one row
        if (attempt == 1) {
            eventLog.append(orderId, OrderEventType.DISPATCH_STARTED, Map.of(), null);
        }
        return attempt;
    }

    /**
     * Throttle for {@code DISPATCH_RETRY_SCHEDULED} (AI support reads the log, so it must stay readable): a retry row
     * is written unless the order's newest event is already a retry with the SAME reason written less than
     * {@code retry-event-interval} ago. So the first retry, every change of reason, and anything that happened in
     * between (an offer expired or declined, ...) are always logged, while an order waiting at the max radius for
     * the same reason gets one row per interval instead of one per round. {@code attempt} in the payload still
     * counts every round. Runs under the order lock, so two rounds cannot both decide to write.
     */
    private boolean shouldLogRetry(UUID orderId, NoOfferReason reason) {
        return events.findLatest(orderId, config.retryEventInterval().toMillis())
                .map(e -> !(OrderEventType.DISPATCH_RETRY_SCHEDULED.name().equals(e.getType())
                        && reason.name().equals(e.getReason()) && e.getRecent()))
                .orElse(true);
    }

    static String obsoleteReason(String status, UUID riderId, boolean hasPendingOffer) {
        if (!OrderStatus.READY.name().equals(status)) {
            return "not_ready";
        }
        if (riderId != null) {
            return "assigned";
        }
        if (hasPendingOffer) {
            return "offer_pending";
        }
        return null;
    }

    // ------------------------------------------------------------------ lookups (no transaction held)

    /** Rider id → the carried order this one can be batched with, for the candidates whose trip fits. */
    private Map<UUID, UUID> batches(DispatchContext order, List<Candidate> candidates) {
        if (!batching.enabled() || candidates.isEmpty()) {
            return Map.of();
        }
        Map<UUID, List<BatchMatcher.Carried>> carried = new HashMap<>();
        orders.findCarriedByRiders(RiderRepository.uuidArray(candidates.stream().map(Candidate::riderId).toList()))
                .forEach(c -> carried.computeIfAbsent(c.getRiderId(), k -> new ArrayList<>())
                        .add(new BatchMatcher.Carried(c.getOrderId(), OrderStatus.PICKED_UP.name().equals(c.getStatus()),
                                new Geo.Point(c.getPickupLat(), c.getPickupLng()),
                                new Geo.Point(c.getDropoffLat(), c.getDropoffLng()))));
        Geo.Point pickup = new Geo.Point(order.getPickupLat(), order.getPickupLng());
        Geo.Point dropoff = new Geo.Point(order.getDropoffLat(), order.getDropoffLng());
        Map<UUID, UUID> batches = new HashMap<>();
        for (Candidate c : candidates) {
            batchMatcher.match(pickup, dropoff, c.distanceM(), carried.getOrDefault(c.riderId(), List.of()))
                    .ifPresent(orderId -> batches.put(c.riderId(), orderId));
        }
        return batches;
    }

    private CandidateSearch.Lookup lookup(UUID orderId, DispatchContext order) {
        long cooldownMs = config.reofferCooldown().toMillis();
        return new CandidateSearch.Lookup() {
            @Override
            public List<Hit> nearest(double radiusM, int count) {
                return locations.nearest(order.getPickupLat(), order.getPickupLng(), radiusM, count).stream()
                        .map(n -> new Hit(n.riderId(), n.distanceM())).toList();
            }

            @Override
            public Set<UUID> eligible(List<UUID> riderIds) {
                return new HashSet<>(riders.findEligible(RiderRepository.uuidArray(riderIds), orderId, cooldownMs));
            }

            @Override
            public Set<UUID> pinged(List<UUID> riderIds) {
                return locations.pinged(riderIds);
            }
        };
    }
}
