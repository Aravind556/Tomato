package com.tomato.live;

import static org.assertj.core.api.Assertions.assertThat;

import com.tomato.live.common.security.Role;
import com.tomato.live.dispatch.entity.OfferStatus;
import com.tomato.live.events.entity.OrderEventType;
import com.tomato.live.orders.entity.OrderStatus;
import com.tomato.live.orders.entity.PaymentStatus;
import com.tomato.live.payments.entity.PaymentOutcome;
import java.util.Arrays;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * CONTEXT.md §3 vocabulary, verbatim. The Java enums are stored and returned as-is, and for
 * {@code order_events.type} (plain text column) the enum is the only guard, so a renamed or added
 * constant is contract drift.
 */
class VocabularyTest {

    private static List<String> names(Class<? extends Enum<?>> type) {
        return Arrays.stream(type.getEnumConstants()).map(Enum::name).toList();
    }

    @Test
    void enumsMatchTheContextVocabularyExactly() {
        assertThat(names(OrderStatus.class))
                .containsExactly("PLACED", "ACCEPTED", "READY", "PICKED_UP", "DELIVERED", "CANCELLED");
        assertThat(names(PaymentStatus.class)).containsExactly("PENDING", "PAID", "FAILED");
        // CONTEXT §3 "payments internals": payment_events.outcome, only for an APPLIED event id (D15)
        assertThat(names(PaymentOutcome.class))
                .containsExactly("PAID", "MARKED_FAILED", "IGNORED_ALREADY_PAID", "IGNORED_ALREADY_FAILED");
        assertThat(names(OfferStatus.class))
                .containsExactly("PENDING", "ACCEPTED", "DECLINED", "EXPIRED", "CANCELLED");
        assertThat(names(Role.class)).containsExactlyInAnyOrder("CUSTOMER", "RESTAURANT", "RIDER", "ADMIN");
        assertThat(names(OrderEventType.class)).containsExactlyInAnyOrder(
                "ORDER_PLACED", "ORDER_CREATE_REPLAYED", "PAYMENT_SUCCEEDED", "PAYMENT_DUPLICATE_IGNORED",
                "PAYMENT_REJECTED", "STATUS_CHANGED", "DISPATCH_STARTED", "OFFER_CREATED", "OFFER_ACCEPTED",
                "OFFER_DECLINED", "OFFER_EXPIRED", "OFFER_LATE_ACCEPT_REJECTED", "DISPATCH_RETRY_SCHEDULED",
                "RIDER_ASSIGNED", "RIDER_RELEASED", "RIDER_WENT_OFFLINE", "ETA_BREACHED");
    }
}
