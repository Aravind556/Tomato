package com.tomato.live.admin.dto;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

/** Response bodies of the admin endpoints. */
public final class AdminDtos {

    private AdminDtos() {
    }

    public record RiderView(UUID id, int capacity, int activeLoad, int pendingOffers, boolean online,
                            Instant lastSeenAt) {
    }

    public record RidersResponse(List<RiderView> riders) {
    }

    public record InvariantsResponse(long doubleAssignedOrders, long ridersOverCapacity) {
    }

    /**
     * {@code GET /api/admin/surge}: hot geohash-6 cells, highest ratio first. {@code lat} / {@code lng} is the cell's
     * centre; the counts cover the cell and its neighbours; {@code ratio} = waiting orders / max(1, available riders).
     */
    public record SurgeResponse(boolean enabled, Instant computedAt, List<SurgeCell> cells) {
    }

    public record SurgeCell(String cell, double lat, double lng, int waitingOrders, int availableRiders,
                            double ratio, BigDecimal multiplier) {
    }

    /** Hikari connection pool snapshot; all zeros before the pool has started. */
    public record DbPool(int active, int idle, int pending, int total, int max) {
    }

    /**
     * Redis circuit breaker (D18): {@code state} CLOSED / OPEN / HALF_OPEN, {@code opens} times it opened,
     * {@code probes} half-open probes, {@code failures} Redis failures / timeouts, {@code pings_shed} pings answered
     * 503 without touching Redis, {@code calls_shed} all shed calls, {@code recovery_grace} true while presence
     * workers must not mark anyone offline.
     */
    public record RedisBreakerMetrics(String state, int consecutiveFailures, long opens, long probes, long failures,
                                      long pingsShed, long callsShed, boolean recoveryGrace) {
    }

    /**
     * Rider presence workers (D17): riders marked online by the came-online flush and the number of UPDATE
     * statements it used, flush failures (ids put back), riders swept offline, RIDER_WENT_OFFLINE events written,
     * and riders fixed by reconcile (both directions).
     */
    public record RiderPresenceMetrics(long cameOnlineFlushed, long cameOnlineUpdates, long cameOnlineFlushFailures,
                                       long sweptOffline, long riderWentOfflineEvents, long reconcileFixes) {
    }

    /**
     * Dispatch (step 5), this instance. Queue sizes ({@code queue_length} = jobs in {@code dispatch:jobs} not yet
     * acknowledged, {@code pending_entries} = delivered but not acknowledged, {@code delayed} = retries waiting in
     * {@code dispatch:delayed}) are sampled by the delayed-retry poller every second ({@code queue_sampled_at}); null
     * before the first sample or when this instance runs no workers. Counters: jobs handled (of which obsolete), job
     * failures (left unacknowledged), jobs claimed from idle consumers, offers made / accepted / declined / expired /
     * cancelled, late accepts rejected, offers made to never-pinged riders (D19 fallback), retries scheduled and moved,
     * jobs re-enqueued by the reconciler, poison jobs dead-lettered after max-deliveries, and {@code rider:{id}:orders}
     * members fixed by the periodic repair (added + removed).
     */
    public record DispatchMetrics(Long queueLength, Long pendingEntries, Long delayed, Instant queueSampledAt,
                                  long jobsHandled, long jobsObsolete, long jobFailures, long jobsClaimed,
                                  long offersMade, long offersAccepted, long offersDeclined, long offersExpired,
                                  long offersCancelled, long lateAcceptsRejected, long unpingedFallbackOffers,
                                  long retriesScheduled, long retriesMoved, long reconciledJobs,
                                  long jobsDeadLettered, long riderOrdersRepaired) {
    }

    public record MetricsResponse(DbPool dbPool, RedisBreakerMetrics redisBreaker, RiderPresenceMetrics riderPresence,
                                  DispatchMetrics dispatch) {
    }
}
