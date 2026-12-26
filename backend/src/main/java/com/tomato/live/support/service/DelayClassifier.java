package com.tomato.live.support.service;

import com.tomato.live.common.config.AppProperties;
import com.tomato.live.common.geo.Geo;
import com.tomato.live.orders.entity.OrderStatus;
import com.tomato.live.riders.repository.LocationStore.TrailPoint;
import java.math.BigDecimal;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import org.springframework.stereotype.Component;

/**
 * Delay reasons by fixed rules over what was recorded for the order. Pure: no I/O, no clock and no LLM, so the same
 * order always gets the same reasons and each rule is unit-tested ({@code DelayClassifierTest}).
 */
@Component
public class DelayClassifier {

    /**
     * What the rules look at. Times are DB clock and null when the step did not happen; {@code now} is the end of a step
     * that is still running (the finish time for a finished order).
     *
     * @param paid            {@code payment_status = PAID}
     * @param prepMinutes     the restaurant's promise when the order was placed, null if unknown
     * @param offersExpired   offers nobody answered in time
     * @param noRiderFound    at least one dispatch round found no rider
     * @param wentOffline     the assigned rider went offline while holding the order
     * @param riderStalled    see {@link #stalled}
     * @param pickupDistanceM rider → restaurant when the accepted offer was made, null if unknown
     * @param tripM           restaurant → customer, straight line
     */
    public record History(OrderStatus status, boolean paid, Instant now, Instant placedAt, Instant paidAt,
                          Instant acceptedAt, Instant readyAt, Instant assignedAt, Integer prepMinutes,
                          int offersExpired, boolean noRiderFound, boolean wentOffline, boolean riderStalled,
                          Long pickupDistanceM, double tripM, BigDecimal surgeMultiplier) {
    }

    /** One reason. {@code minutes} = time lost to it, null when it cannot be put in minutes. */
    public record Finding(DelayReason code, Long minutes, String detail) {
    }

    private final AppProperties.Support rules;

    public DelayClassifier(AppProperties properties) {
        this.rules = properties.support();
    }

    /** Every reason that applies: the one that cost the most minutes first, then in the order of the phases. */
    public List<Finding> classify(History h) {
        List<Finding> found = new ArrayList<>();

        if (!h.paid() && h.status() == OrderStatus.PLACED) {
            long waited = minutes(h.placedAt(), h.now());
            found.add(new Finding(DelayReason.PAYMENT_PENDING, waited, "the payment has not been received yet"));
        } else if (longer(h.placedAt(), h.paidAt(), rules.slowPayment())) {
            long took = minutes(h.placedAt(), h.paidAt());
            found.add(new Finding(DelayReason.PAYMENT_PENDING, took, "the payment took " + took + " min"));
        }

        if (h.paid()) {
            Instant from = h.paidAt() == null ? h.placedAt() : h.paidAt();
            Instant to = h.acceptedAt() == null ? h.now() : h.acceptedAt();
            if (longer(from, to, rules.slowAccept())) {
                long took = minutes(from, to);
                found.add(new Finding(DelayReason.RESTAURANT_SLOW_ACCEPT, took, h.acceptedAt() == null
                        ? "the restaurant has not confirmed the order for " + took + " min"
                        : "the restaurant took " + took + " min to confirm the order"));
            }
        }

        if (h.acceptedAt() != null && h.prepMinutes() != null) {
            Instant to = h.readyAt() == null ? h.now() : h.readyAt();
            long over = minutes(h.acceptedAt(), to) - h.prepMinutes();
            if (over >= 1) {
                found.add(new Finding(DelayReason.PREP_OVERRUN, over,
                        "the kitchen needed " + over + " min more than planned"));
            }
        }

        if (h.readyAt() != null) {
            boolean searching = h.status() == OrderStatus.READY && h.assignedAt() == null;
            Instant to = h.assignedAt() == null ? h.now() : h.assignedAt();
            long waited = minutes(h.readyAt(), to);
            if (h.noRiderFound() && (searching || longer(h.readyAt(), to, rules.slowAssign()))) {
                found.add(new Finding(DelayReason.NO_RIDER_AVAILABLE, waited, "no rider was free near the restaurant"));
            }
            if (h.offersExpired() >= rules.offerTimeouts()) {
                found.add(new Finding(DelayReason.OFFER_TIMEOUTS, waited,
                        h.offersExpired() + " offers to riders were not answered in time"));
            }
        }

        if (h.pickupDistanceM() != null && h.pickupDistanceM() > rules.farPickupM()) {
            found.add(new Finding(DelayReason.RIDER_FAR_FROM_PICKUP, null,
                    "the nearest free rider was " + km(h.pickupDistanceM()) + " km from the restaurant"));
        }
        if (h.riderStalled()) {
            found.add(new Finding(DelayReason.RIDER_STALLED, rules.stalledFor().toMinutes(),
                    "the rider has hardly moved for " + rules.stalledFor().toMinutes() + " min"));
        }
        if (h.wentOffline()) {
            found.add(new Finding(DelayReason.RIDER_OFFLINE, null, "we lost contact with the rider's phone"));
        }
        if (h.surgeMultiplier() != null && h.surgeMultiplier().compareTo(BigDecimal.ONE) > 0) {
            found.add(new Finding(DelayReason.HIGH_DEMAND_SURGE, null, "demand in the area was high"));
        }
        if (h.tripM() > rules.longDistanceM()) {
            found.add(new Finding(DelayReason.LONG_DISTANCE, null,
                    "the restaurant is " + km(h.tripM()) + " km from the delivery address"));
        }

        // Stable sort: equal minutes keep the order of the phases; reasons without minutes go last.
        found.sort((a, b) -> Long.compare(b.minutes() == null ? -1 : b.minutes(),
                a.minutes() == null ? -1 : a.minutes()));
        return List.copyOf(found);
    }

    /**
     * True when the trail covers at least {@code stalledFor}, is still being written, and every point of that time lies
     * within {@code stalledWithinM} of the last one. A rider near its target (waiting for food, handing over) is not
     * stalled: the caller checks that.
     */
    public boolean stalled(List<TrailPoint> trail, long nowMs) {
        if (trail.isEmpty()) {
            return false;
        }
        TrailPoint last = trail.getLast();
        long windowMs = rules.stalledFor().toMillis();
        if (nowMs - last.atMs() > windowMs / 2 || last.atMs() - trail.getFirst().atMs() < windowMs) {
            return false; // silent (that is RIDER_OFFLINE), or not watched long enough
        }
        return trail.stream().filter(p -> last.atMs() - p.atMs() <= windowMs)
                .allMatch(p -> Geo.distanceMeters(p.lat(), p.lng(), last.lat(), last.lng()) < rules.stalledWithinM());
    }

    static String km(double metres) {
        return String.format(Locale.ROOT, "%.1f", metres / 1000);
    }

    private static boolean longer(Instant from, Instant to, Duration limit) {
        return from != null && to != null && Duration.between(from, to).compareTo(limit) > 0;
    }

    private static long minutes(Instant from, Instant to) {
        return Math.max(0, Duration.between(from, to).toMinutes());
    }
}
