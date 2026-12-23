package com.tomato.live.orders.entity;

import java.util.UUID;

/** CONTEXT.md §3 DispatchState: the sub-state shown as {@code order.dispatch.state}. */
public enum DispatchState {
    WAITING, SEARCHING, OFFERED, ASSIGNED;

    /**
     * WAITING before READY; READY: ASSIGNED with a rider, else OFFERED when the order has a live PENDING offer
     * ({@code liveOffer}, step 5), else SEARCHING; null once picked up or terminal.
     */
    public static DispatchState of(OrderStatus status, UUID riderId, boolean liveOffer) {
        if (status == OrderStatus.READY && riderId == null && liveOffer) {
            return OFFERED;
        }
        return switch (status) {
            case PLACED, ACCEPTED -> WAITING;
            case READY -> riderId != null ? ASSIGNED : SEARCHING;
            case PICKED_UP, DELIVERED, CANCELLED -> null;
        };
    }
}
