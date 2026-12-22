package com.tomato.live.orders.entity;

import java.util.UUID;

/** CONTEXT.md §3 DispatchState: the sub-state shown as {@code order.dispatch.state}. */
public enum DispatchState {
    WAITING, SEARCHING, OFFERED, ASSIGNED;

    /**
     * Step 2 derivation from the order row alone: WAITING before READY, ASSIGNED when READY with a rider,
     * SEARCHING when READY without one, null once picked up or terminal. Step 5 adds OFFERED (a live
     * PENDING offer), which needs the offers table.
     */
    public static DispatchState of(OrderStatus status, UUID riderId) {
        return switch (status) {
            case PLACED, ACCEPTED -> WAITING;
            case READY -> riderId != null ? ASSIGNED : SEARCHING;
            case PICKED_UP, DELIVERED, CANCELLED -> null;
        };
    }
}
