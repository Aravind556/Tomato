package com.tomato.live.tracking.service;

import com.tomato.live.common.config.AppProperties;
import com.tomato.live.common.geo.Geo;
import com.tomato.live.orders.entity.OrderStatus;
import com.tomato.live.riders.service.SpeedModel;
import java.time.Duration;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

/**
 * ETA math (PRD §3.6). Pure: no I/O, no clock, so it is unit-tested in isolation ({@code EtaCalculatorTest}).
 * <p>
 * Model: road distance ≈ straight-line distance ({@link com.tomato.live.common.geo.Geo#distanceMeters}) × road
 * factor (1.3); speed = the rider's EWMA from pings ({@code speed_ewma} in {@code rider:{id}}), clamped to the
 * {@link SpeedModel} range (10-35 km/h), or its default (20 km/h) when unknown.
 */
@Component
public class EtaCalculator {

    /** Which leg the ETA covers. Vocabulary: CONTEXT.md §3. */
    public enum Phase { TO_PICKUP, TO_DROPOFF }

    /** The fixed points of one order: restaurant (pickup) and customer (dropoff). */
    public record Route(double pickupLat, double pickupLng, double dropoffLat, double dropoffLng) {
    }

    /** Whole seconds until delivery, and the leg the rider is on. */
    public record Eta(long seconds, Phase phase) {
    }

    private final double roadFactor;
    private final Duration handover;
    private final SpeedModel speed;

    @Autowired
    public EtaCalculator(AppProperties properties) {
        this(properties.tracking().roadFactor(), properties.tracking().handover(), SpeedModel.of(properties.riders()));
    }

    public EtaCalculator(double roadFactor, Duration handover, SpeedModel speed) {
        this.roadFactor = roadFactor;
        this.handover = handover;
        this.speed = speed;
    }

    /**
     * Seconds until delivery for the leg the rider is on. The spec is {@code EtaCalculatorTest}.
     * <ul>
     *   <li>{@code READY} (a rider is assigned and riding to the restaurant; the food is ready, so no prep time is
     *       left): road distance rider → restaurant + restaurant → customer, divided by the speed, plus the
     *       {@code handover} time. Phase {@code TO_PICKUP}.</li>
     *   <li>{@code PICKED_UP}: road distance rider → customer, divided by the speed. Phase {@code TO_DROPOFF}.</li>
     *   <li>Any other status: {@code null} (no rider on the road for this order).</li>
     *   <li>Speed: {@code speedMps} clamped with {@link SpeedModel#clamp}; {@code null} → {@link SpeedModel#defaultMps}.
     *       </li>
     *   <li>Round the travel seconds UP to a whole second ({@link Math#ceil}); a rider standing at the target is 0 s
     *       of travel.</li>
     * </ul>
     *
     * @param status   the order's current status
     * @param riderLat the rider's latest position
     * @param riderLng the rider's latest position
     * @param speedMps the rider's EWMA speed in m/s, or null if unknown
     * @param route    the order's pickup and dropoff
     * @return the ETA, or null when the status has no rider ETA
     */
    public Eta estimate(OrderStatus status, double riderLat, double riderLng, Double speedMps, Route route) {
        // The status decides the leg (= the phase); a switch EXPRESSION must cover every case, hence `default`.
        Phase phase = switch (status) {
            case READY -> Phase.TO_PICKUP;      // rider assigned, riding to the restaurant (food is ready)
            case PICKED_UP -> Phase.TO_DROPOFF; // rider has the food, riding to the customer
            default -> null;                    // PLACED, ACCEPTED, DELIVERED, CANCELLED: nobody on the road
        };
        if (phase == null) {
            return null;
        }

        // Straight-line metres of what is left to ride.
        double straightM = switch (phase) {
            case TO_PICKUP -> Geo.distanceMeters(riderLat, riderLng, route.pickupLat(), route.pickupLng())
                    + Geo.distanceMeters(route.pickupLat(), route.pickupLng(), route.dropoffLat(), route.dropoffLng());
            case TO_DROPOFF -> Geo.distanceMeters(riderLat, riderLng, route.dropoffLat(), route.dropoffLng());
        };

        // Roads are not straight lines; unknown speed → default, known speed → clamped (a GPS spike of 0 or 80 km/h
        // must not turn the ETA into hours or seconds).
        double mps = speedMps == null ? speed.defaultMps() : speed.clamp(speedMps);
        long travelSeconds = (long) Math.ceil(straightM * roadFactor / mps);

        // Before pickup the rider also waits at the counter for the handover.
        long seconds = phase == Phase.TO_PICKUP ? travelSeconds + handover.toSeconds() : travelSeconds;
        return new Eta(seconds, phase);
    }
}
