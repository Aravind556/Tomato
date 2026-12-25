package com.tomato.live.orders.service;

import com.tomato.live.common.error.ApiException;
import com.tomato.live.common.error.ErrorCode;
import com.tomato.live.orders.service.NormalizedOrder.LineItem;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.List;
import java.util.Map;

/**
 * Order money and promise maths (D6: decimal rupees, 2 dp, half-up). Pure: no I/O.
 * <ul>
 *   <li>{@code subtotal} = Σ qty × unit_price</li>
 *   <li>{@code delivery_fee} = 25.00 + 8.00 × straight-line km (restaurant → dropoff)</li>
 *   <li>{@code total} = subtotal + delivery_fee × surge_multiplier (surge fixed into the total at creation)</li>
 *   <li>promise = prep minutes + travel at 20 km/h + 5 min buffer, added to the DB clock on insert</li>
 * </ul>
 */
public final class OrderPricing {

    public static final BigDecimal BASE_DELIVERY_FEE = new BigDecimal("25.00");
    public static final BigDecimal FEE_PER_KM = new BigDecimal("8.00");
    /** No surge (the pickup is not in a hot cell, see {@code SurgeService}). */
    public static final BigDecimal NO_SURGE = new BigDecimal("1.00");
    public static final double TRAVEL_SPEED_KMH = 20.0;
    public static final long PROMISE_BUFFER_SECONDS = 5 * 60;
    /** Largest value of {@code numeric(10,2)}. */
    public static final BigDecimal MAX_AMOUNT = new BigDecimal("99999999.99");
    /** A dropoff farther than this (straight line from the restaurant) is rejected with 400. */
    public static final double MAX_DROPOFF_DISTANCE_M = 50_000;

    private OrderPricing() {
    }

    public record Quote(BigDecimal subtotal, BigDecimal deliveryFee, BigDecimal surgeMultiplier, BigDecimal total,
                        long distanceM, long travelSeconds, long promiseSeconds) {
    }

    public static Quote quote(List<LineItem> items, double distanceMeters, int prepMinutes, BigDecimal surge) {
        BigDecimal subtotal = items.stream().map(LineItem::lineTotal)
                .reduce(BigDecimal.ZERO, BigDecimal::add).setScale(2, RoundingMode.HALF_UP);
        BigDecimal fee = deliveryFee(distanceMeters);
        BigDecimal surgeMultiplier = surge.setScale(2, RoundingMode.HALF_UP);
        BigDecimal total = subtotal.add(fee.multiply(surgeMultiplier)).setScale(2, RoundingMode.HALF_UP);
        if (total.compareTo(MAX_AMOUNT) > 0) {
            throw new ApiException(ErrorCode.VALIDATION_FAILED, "Order total is too large",
                    Map.of("fields", List.of(Map.of("field", "items", "message", "order total exceeds " + MAX_AMOUNT))));
        }
        long travel = travelSeconds(distanceMeters);
        long promise = prepMinutes * 60L + travel + PROMISE_BUFFER_SECONDS;
        return new Quote(subtotal, fee, surgeMultiplier, total, Math.round(distanceMeters), travel, promise);
    }

    /** 400 {@code VALIDATION_FAILED} on field {@code delivery} when the dropoff is more than 50 km away. */
    public static void requireDropoffInRange(double distanceMeters) {
        if (distanceMeters > MAX_DROPOFF_DISTANCE_M) {
            throw new ApiException(ErrorCode.VALIDATION_FAILED, "Dropoff is too far from the restaurant",
                    Map.of("fields", List.of(Map.of("field", "delivery", "message",
                            "dropoff must be within " + Math.round(MAX_DROPOFF_DISTANCE_M / 1000)
                                    + " km of the restaurant (straight line)"))));
        }
    }

    /** 25.00 + 8.00 × km, rounded half-up to 2 dp. */
    public static BigDecimal deliveryFee(double distanceMeters) {
        BigDecimal km = BigDecimal.valueOf(distanceMeters).movePointLeft(3);
        return BASE_DELIVERY_FEE.add(FEE_PER_KM.multiply(km)).setScale(2, RoundingMode.HALF_UP);
    }

    /** Seconds to cover the distance at {@link #TRAVEL_SPEED_KMH}, rounded to the nearest second. */
    public static long travelSeconds(double distanceMeters) {
        return Math.round(distanceMeters / (TRAVEL_SPEED_KMH * 1000.0 / 3600.0));
    }
}
