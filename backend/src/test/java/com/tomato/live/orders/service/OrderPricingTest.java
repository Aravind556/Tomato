package com.tomato.live.orders.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.tomato.live.common.error.ApiException;
import com.tomato.live.common.error.ErrorCode;
import com.tomato.live.orders.service.NormalizedOrder.LineItem;
import com.tomato.live.orders.service.OrderPricing.Quote;
import java.math.BigDecimal;
import java.util.Collections;
import java.util.List;
import org.junit.jupiter.api.Test;

class OrderPricingTest {

    private static LineItem item(int qty, String price) {
        return new LineItem("X", null, qty, new BigDecimal(price));
    }

    @Test
    void subtotalFeeTotalAndPromise() {
        Quote q = OrderPricing.quote(List.of(item(2, "120.00"), item(1, "200.00")), 2_500, 15, OrderPricing.NO_SURGE);
        assertThat(q.subtotal()).isEqualByComparingTo("440.00");
        assertThat(q.deliveryFee()).isEqualByComparingTo("45.00");     // 25 + 8 × 2.5
        assertThat(q.surgeMultiplier()).isEqualByComparingTo("1.00");
        assertThat(q.total()).isEqualByComparingTo("485.00");
        assertThat(q.distanceM()).isEqualTo(2_500);
        assertThat(q.travelSeconds()).isEqualTo(450);                   // 2.5 km at 20 km/h
        assertThat(q.promiseSeconds()).isEqualTo(15 * 60 + 450 + 300);  // prep + travel + 5 min
        for (BigDecimal amount : List.of(q.subtotal(), q.deliveryFee(), q.surgeMultiplier(), q.total())) {
            assertThat(amount.scale()).isEqualTo(2);
        }
    }

    @Test
    void deliveryFeeRoundsHalfUpToTwoDecimals() {
        assertThat(OrderPricing.deliveryFee(0)).isEqualByComparingTo("25.00");
        assertThat(OrderPricing.deliveryFee(0.625)).isEqualByComparingTo("25.01");    // 25.005 → 25.01 (half-even: 25.00)
        assertThat(OrderPricing.deliveryFee(1_875.625)).isEqualByComparingTo("40.01"); // 40.005 → 40.01
        assertThat(OrderPricing.deliveryFee(1_234.4)).isEqualByComparingTo("34.88");   // 34.8752
        assertThat(OrderPricing.deliveryFee(1_000.0625)).isEqualByComparingTo("33.00"); // 33.0005
        assertThat(OrderPricing.deliveryFee(1_000.0625).scale()).isEqualTo(2);
    }

    @Test
    void surgeMultipliesOnlyTheDeliveryFee() {
        Quote q = OrderPricing.quote(List.of(item(2, "120.00"), item(1, "200.00")), 2_500, 15, new BigDecimal("1.5"));
        assertThat(q.surgeMultiplier()).isEqualByComparingTo("1.50");
        assertThat(q.total()).isEqualByComparingTo("507.50");            // 440 + 45 × 1.5
    }

    @Test
    void travelTimeAtTwentyKmPerHour() {
        assertThat(OrderPricing.travelSeconds(0)).isZero();
        assertThat(OrderPricing.travelSeconds(1_000)).isEqualTo(180);
        assertThat(OrderPricing.travelSeconds(4_000)).isEqualTo(720);
        assertThat(OrderPricing.travelSeconds(2_223.9)).isEqualTo(400);
    }

    @Test
    void totalAboveTheColumnLimitIsAValidationError() {
        List<LineItem> huge = Collections.nCopies(50, item(50, "100000.00"));
        assertThatThrownBy(() -> OrderPricing.quote(huge, 1_000, 15, OrderPricing.NO_SURGE))
                .isInstanceOfSatisfying(ApiException.class,
                        e -> assertThat(e.code()).isEqualTo(ErrorCode.VALIDATION_FAILED));
    }

    @Test
    void dropoffMoreThan50KmAwayIsAValidationErrorOnTheDeliveryField() {
        assertThatCode(() -> OrderPricing.requireDropoffInRange(0)).doesNotThrowAnyException();
        assertThatCode(() -> OrderPricing.requireDropoffInRange(49_000)).doesNotThrowAnyException();
        assertThatCode(() -> OrderPricing.requireDropoffInRange(OrderPricing.MAX_DROPOFF_DISTANCE_M))
                .doesNotThrowAnyException();   // exactly 50 km is allowed
        for (double tooFar : new double[] {50_000.5, 51_000, 5_000_000}) {
            assertThatThrownBy(() -> OrderPricing.requireDropoffInRange(tooFar))
                    .isInstanceOfSatisfying(ApiException.class, e -> {
                        assertThat(e.code()).isEqualTo(ErrorCode.VALIDATION_FAILED);
                        assertThat(e.details()).containsKey("fields");
                        assertThat(e.details().get("fields").toString()).contains("field=delivery");
                    });
        }
    }

    @Test
    void zeroPricedItemsAreAllowed() {
        Quote q = OrderPricing.quote(List.of(item(3, "0.00")), 1_000, 10, OrderPricing.NO_SURGE);
        assertThat(q.subtotal()).isEqualByComparingTo("0.00");
        assertThat(q.total()).isEqualByComparingTo("33.00");
    }
}
