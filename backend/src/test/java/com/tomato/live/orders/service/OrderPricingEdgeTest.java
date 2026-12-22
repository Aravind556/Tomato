package com.tomato.live.orders.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.tomato.live.common.error.ApiException;
import com.tomato.live.common.error.ErrorCode;
import com.tomato.live.orders.service.NormalizedOrder.LineItem;
import com.tomato.live.orders.service.OrderPricing.Quote;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Random;
import org.junit.jupiter.api.Test;

/** Money edge cases (D6): half-cent rounding with surge, the numeric(10,2) limit, and a randomized invariant. */
class OrderPricingEdgeTest {

    private static LineItem item(int qty, String price) {
        return new LineItem("X", null, qty, new BigDecimal(price));
    }

    private static void assertRejected(List<LineItem> items, double distance, String surge) {
        assertThatThrownBy(() -> OrderPricing.quote(items, distance, 15, new BigDecimal(surge)))
                .isInstanceOfSatisfying(ApiException.class,
                        e -> assertThat(e.code()).isEqualTo(ErrorCode.VALIDATION_FAILED));
    }

    @Test
    void halfCentAfterSurgeRoundsHalfUpNotHalfEven() {
        // 3.75 m → fee 25 + 0.03 = 25.03; × 1.50 = 37.545; 100.00 + 37.545 = 137.545 → 137.55 (half-even: 137.54)
        Quote q = OrderPricing.quote(List.of(item(1, "100.00")), 3.75, 15, new BigDecimal("1.50"));
        assertThat(q.deliveryFee()).isEqualByComparingTo("25.03");
        assertThat(q.total()).isEqualByComparingTo("137.55");
        assertThat(q.total().scale()).isEqualTo(2);
    }

    @Test
    void storedValuesAlwaysRecomputeTheStoredTotal() {
        // the stored (rounded) surge is what multiplies the fee, so subtotal + fee × surge from the row
        // always gives back the row's total (webhook amount checks rely on it)
        Quote q = OrderPricing.quote(List.of(item(3, "33.33")), 1_234.5, 15, new BigDecimal("1.255"));
        assertThat(q.surgeMultiplier()).isEqualByComparingTo("1.26");
        assertThat(q.total()).isEqualByComparingTo(
                q.subtotal().add(q.deliveryFee().multiply(q.surgeMultiplier())).setScale(2, RoundingMode.HALF_UP));
    }

    @Test
    void totalAtTheColumnLimitPassesAndOneCentMoreIsRejected() {
        Quote max = OrderPricing.quote(List.of(item(1, "99999974.99")), 0, 15, OrderPricing.NO_SURGE);
        assertThat(max.total()).isEqualByComparingTo("99999999.99");
        assertRejected(List.of(item(1, "99999975.00")), 0, "1.00");
        // the limit applies after surge
        Quote surged = OrderPricing.quote(List.of(item(1, "99999949.99")), 0, 15, new BigDecimal("2.00"));
        assertThat(surged.total()).isEqualByComparingTo("99999999.99");
        assertRejected(List.of(item(1, "99999950.00")), 0, "2.00");
    }

    @Test
    void largeQuantitiesNearTheLimitAreExact() {
        // 50 items × qty 50 = 2500 units
        List<LineItem> fits = Collections.nCopies(50, item(50, "39999.98"));     // 99,999,950.00 + 25.00
        Quote q = OrderPricing.quote(fits, 0, 15, OrderPricing.NO_SURGE);
        assertThat(q.subtotal()).isEqualByComparingTo("99999950.00");
        assertThat(q.total()).isEqualByComparingTo("99999975.00");
        assertRejected(Collections.nCopies(50, item(50, "39999.99")), 0, "1.00"); // 99,999,975.00 + 25.00
    }

    @Test
    void randomizedTotalIsSubtotalPlusFeeTimesSurgeAndExactWithoutSurge() {
        Random random = new Random(20261222);
        for (int n = 0; n < 5_000; n++) {
            List<LineItem> items = new ArrayList<>();
            BigDecimal expectedSubtotal = BigDecimal.ZERO;
            for (int i = 0, count = 1 + random.nextInt(5); i < count; i++) {
                int qty = 1 + random.nextInt(50);
                BigDecimal price = BigDecimal.valueOf(random.nextInt(10_000_000), 2);   // 0.00 .. 99999.99
                items.add(new LineItem("I" + i, null, qty, price));
                expectedSubtotal = expectedSubtotal.add(price.multiply(BigDecimal.valueOf(qty)));
            }
            double distance = random.nextDouble() * 20_000;
            BigDecimal surge = n % 2 == 0 ? OrderPricing.NO_SURGE : BigDecimal.valueOf(100 + random.nextInt(201), 2);

            Quote q = OrderPricing.quote(items, distance, 15, surge);
            String c = "case " + n;
            assertThat(q.subtotal()).as(c).isEqualByComparingTo(expectedSubtotal);
            BigDecimal expectedFee = new BigDecimal("25.00")
                    .add(new BigDecimal("8.00").multiply(BigDecimal.valueOf(distance).movePointLeft(3)))
                    .setScale(2, RoundingMode.HALF_UP);
            assertThat(q.deliveryFee()).as(c).isEqualByComparingTo(expectedFee);
            for (BigDecimal amount : List.of(q.subtotal(), q.deliveryFee(), q.surgeMultiplier(), q.total())) {
                assertThat(amount.scale()).as(c).isEqualTo(2);
            }
            BigDecimal exact = q.subtotal().add(q.deliveryFee().multiply(q.surgeMultiplier()));
            assertThat(q.total()).as(c).isEqualByComparingTo(exact.setScale(2, RoundingMode.HALF_UP));
            if (surge.compareTo(BigDecimal.ONE) == 0) {
                assertThat(q.total()).as("%s: no rounding without surge", c).isEqualByComparingTo(exact);
            }
            assertThat(q.total().subtract(exact).abs()).as(c).isLessThanOrEqualTo(new BigDecimal("0.005"));
        }
    }
}
