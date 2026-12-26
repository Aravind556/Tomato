package com.tomato.live.support.service;

import com.tomato.live.orders.entity.OrderStatus;
import com.tomato.live.orders.entity.PaymentStatus;
import com.tomato.live.support.service.DelayClassifier.Finding;
import java.util.EnumSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;

/** Builds {@link OrderFacts} for the unit tests: an order that went through every status up to the current one. */
final class FactsFixture {

    private FactsFixture() {
    }

    static OrderFacts facts(OrderStatus status, boolean rider, Long late, Long eta, Finding... delays) {
        Set<OrderStatus> reached = EnumSet.of(OrderStatus.PLACED, status);
        if (status != OrderStatus.CANCELLED) {
            for (OrderStatus s : OrderStatus.values()) {
                if (s.ordinal() <= status.ordinal()) {
                    reached.add(s);
                }
            }
        }
        boolean finished = status == OrderStatus.DELIVERED || status == OrderStatus.CANCELLED;
        return new OrderFacts(UUID.randomUUID(), status, reached,
                status == OrderStatus.PLACED ? PaymentStatus.PENDING : PaymentStatus.PAID, rider,
                List.of(new OrderFacts.Step("order placed", 41)), late, late != null || finished ? null : 22L,
                eta == null ? null : eta * 60, eta, eta == null ? null : 1_840L, 0, List.of(delays));
    }
}
