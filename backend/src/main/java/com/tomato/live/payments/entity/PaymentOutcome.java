package com.tomato.live.payments.entity;

/**
 * What the delivery that APPLIED (claimed) a webhook event id did; stored as text in {@code payment_events.outcome}.
 * A rejected amount is not an outcome here: it never claims the event id (D15) and is recorded only as a
 * {@code PAYMENT_REJECTED} order event.
 */
public enum PaymentOutcome {
    /** payment.succeeded accepted: the order moved to PAID. */
    PAID,
    /** payment.failed accepted: the order moved from PENDING to FAILED. */
    MARKED_FAILED,
    /** A success or failure for an order that is already PAID (or a failure for one already FAILED): no change. */
    IGNORED_ALREADY_PAID,
    IGNORED_ALREADY_FAILED
}
