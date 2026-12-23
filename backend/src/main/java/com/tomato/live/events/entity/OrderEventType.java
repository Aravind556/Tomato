package com.tomato.live.events.entity;

/** CONTEXT.md §3 OrderEventType; {@code order_events.type} is plain text, so this enum is the guard. */
public enum OrderEventType {
    ORDER_PLACED,
    ORDER_CREATE_REPLAYED,
    PAYMENT_SUCCEEDED,
    PAYMENT_DUPLICATE_IGNORED,
    PAYMENT_REJECTED,
    STATUS_CHANGED,
    DISPATCH_STARTED,
    OFFER_CREATED,
    OFFER_ACCEPTED,
    OFFER_DECLINED,
    OFFER_EXPIRED,
    OFFER_LATE_ACCEPT_REJECTED,
    OFFER_CANCELLED,
    DISPATCH_RETRY_SCHEDULED,
    RIDER_ASSIGNED,
    RIDER_RELEASED,
    RIDER_WENT_OFFLINE,
    ETA_BREACHED
}
