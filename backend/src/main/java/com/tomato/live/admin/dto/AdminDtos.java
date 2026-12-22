package com.tomato.live.admin.dto;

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

    public record MetricsResponse(DbPool dbPool, RedisBreakerMetrics redisBreaker, RiderPresenceMetrics riderPresence) {
    }
}
