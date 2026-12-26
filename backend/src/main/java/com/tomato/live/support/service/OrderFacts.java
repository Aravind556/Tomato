package com.tomato.live.support.service;

import com.tomato.live.orders.entity.OrderStatus;
import com.tomato.live.orders.entity.PaymentStatus;
import java.util.List;
import java.util.Set;
import java.util.UUID;

/**
 * Everything support may say about one order, read once: the tools, the template and the grounding guard all use the same
 * values, so they cannot disagree. Holds no rider id, name, address or coordinates (it is sent to the LLM provider).
 *
 * @param reached              every status the order has had, including the current one
 * @param steps                what happened, oldest first
 * @param minutesLate          minutes past the promise (rounded up), null when not late
 * @param minutesUntilPromised minutes left until the promise, null when late, finished or without a promise
 * @param etaMinutes           live ETA (rounded up), null unless a rider with a known position is on the way
 * @param riderDistanceM       straight line from the rider to the next stop, null like {@code etaSeconds}
 */
public record OrderFacts(UUID orderId, OrderStatus status, Set<OrderStatus> reached, PaymentStatus paymentStatus,
                         boolean riderAssigned, List<Step> steps, Long minutesLate,
                         Long minutesUntilPromised, Long etaSeconds, Long etaMinutes, Long riderDistanceM,
                         int offersExpired, List<DelayClassifier.Finding> delays) {

    /** One step of the order in plain words. */
    public record Step(String step, long minutesAgo) {
    }

    public boolean late() {
        return minutesLate != null;
    }

    public boolean finished() {
        return status == OrderStatus.DELIVERED || status == OrderStatus.CANCELLED;
    }
}
