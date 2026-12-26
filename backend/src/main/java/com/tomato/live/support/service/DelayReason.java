package com.tomato.live.support.service;

/** Why an order is slow (CONTEXT.md §3 DelayReason), in the order in which an order goes through these phases. */
public enum DelayReason {
    PAYMENT_PENDING,
    RESTAURANT_SLOW_ACCEPT,
    PREP_OVERRUN,
    NO_RIDER_AVAILABLE,
    OFFER_TIMEOUTS,
    RIDER_FAR_FROM_PICKUP,
    RIDER_STALLED,
    RIDER_OFFLINE,
    HIGH_DEMAND_SURGE,
    LONG_DISTANCE
}
