package com.tomato.live.admin;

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
}
