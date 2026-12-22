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

    public record MetricsResponse(DbPool dbPool) {
    }
}
