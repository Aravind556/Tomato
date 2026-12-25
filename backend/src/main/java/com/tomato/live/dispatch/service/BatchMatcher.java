package com.tomato.live.dispatch.service;

import com.tomato.live.common.config.AppProperties;
import com.tomato.live.common.geo.Geo;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/**
 * Decides whether a new order can share the trip of a rider who already carries orders (PRD §3.9). Pure: no I/O.
 * Every carried order must fit, not just one, so a rider with a larger capacity is not sent in two directions.
 */
final class BatchMatcher {

    /** An order the rider holds. {@code pickedUp}: the food is on board, so its pickup no longer matters. */
    record Carried(UUID orderId, boolean pickedUp, Geo.Point pickup, Geo.Point dropoff) {
    }

    private final AppProperties.Batching config;

    BatchMatcher(AppProperties.Batching config) {
        this.config = config;
    }

    /**
     * The carried order this one would be batched with (the first of {@code carried}), or empty when the rider
     * carries nothing or any carried order does not fit.
     *
     * @param riderToPickupM the rider's distance to the new pickup
     */
    Optional<UUID> match(Geo.Point pickup, Geo.Point dropoff, double riderToPickupM, List<Carried> carried) {
        if (carried.isEmpty() || !carried.stream().allMatch(c -> fits(pickup, dropoff, riderToPickupM, c))) {
            return Optional.empty();
        }
        return Optional.of(carried.getFirst().orderId());
    }

    private boolean fits(Geo.Point pickup, Geo.Point dropoff, double riderToPickupM, Carried c) {
        double pickupGapM = c.pickedUp() ? riderToPickupM : distance(c.pickup(), pickup);
        return pickupGapM <= config.pickupRadiusM()
                && Geo.bearingDifference(Geo.bearingDegrees(pickup, c.dropoff()),
                        Geo.bearingDegrees(pickup, dropoff)) <= config.maxBearingDegrees()
                && detourM(pickup, c.dropoff(), dropoff) <= config.maxDetourM();
    }

    /** Pickup → both dropoffs in the better order, minus going straight to the farther one. */
    static double detourM(Geo.Point pickup, Geo.Point a, Geo.Point b) {
        double toA = distance(pickup, a);
        double toB = distance(pickup, b);
        return Math.min(toA, toB) + distance(a, b) - Math.max(toA, toB);
    }

    private static double distance(Geo.Point a, Geo.Point b) {
        return Geo.distanceMeters(a.lat(), a.lng(), b.lat(), b.lng());
    }
}
