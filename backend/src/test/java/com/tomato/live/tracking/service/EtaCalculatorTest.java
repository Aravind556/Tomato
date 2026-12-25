package com.tomato.live.tracking.service;

import static org.assertj.core.api.Assertions.assertThat;

import com.tomato.live.common.geo.Geo;
import com.tomato.live.orders.entity.OrderStatus;
import com.tomato.live.riders.service.SpeedModel;
import com.tomato.live.tracking.service.EtaCalculator.Eta;
import com.tomato.live.tracking.service.EtaCalculator.Phase;
import com.tomato.live.tracking.service.EtaCalculator.Route;
import java.time.Duration;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

/** ETA per leg, speed clamping and rounding. Distances along a meridian, where 0.01° of latitude ≈ 1112 m. */
class EtaCalculatorTest {

    private static final double ROAD = 1.3;
    private static final Duration HANDOVER = Duration.ofMinutes(2);
    // alpha (unused here), min 10 km/h, max 35 km/h, default 20 km/h, all in m/s
    private static final SpeedModel SPEED = new SpeedModel(0.3, SpeedModel.kmhToMps(10), SpeedModel.kmhToMps(35),
            SpeedModel.kmhToMps(20));

    private static final double LNG = 77.59;
    private static final Route ROUTE = new Route(12.97, LNG, 12.99, LNG); // restaurant → customer ≈ 2224 m

    private final EtaCalculator eta = new EtaCalculator(ROAD, HANDOVER, SPEED);

    private static double meters(double lat1, double lat2) {
        return Geo.distanceMeters(lat1, LNG, lat2, LNG);
    }

    @Test
    void pickedUpIsRiderToCustomerRoadDistanceOverSpeed() {
        Eta result = eta.estimate(OrderStatus.PICKED_UP, 12.98, LNG, 5.0, ROUTE);

        long expected = (long) Math.ceil(meters(12.98, 12.99) * ROAD / 5.0);
        assertThat(result).isEqualTo(new Eta(expected, Phase.TO_DROPOFF));
        assertThat(expected).isBetween(285L, 295L); // sanity: ≈ 1112 m × 1.3 / 5 m/s
    }

    @Test
    void readyAddsTheRestaurantLegAndTheHandover() {
        Eta result = eta.estimate(OrderStatus.READY, 12.96, LNG, 5.0, ROUTE);

        double road = (meters(12.96, 12.97) + meters(12.97, 12.99)) * ROAD;
        long expected = (long) Math.ceil(road / 5.0) + HANDOVER.toSeconds();
        assertThat(result).isEqualTo(new Eta(expected, Phase.TO_PICKUP));
    }

    @Test
    void unknownSpeedUsesTheDefault() {
        Eta result = eta.estimate(OrderStatus.PICKED_UP, 12.98, LNG, null, ROUTE);

        assertThat(result.seconds()).isEqualTo((long) Math.ceil(meters(12.98, 12.99) * ROAD / SPEED.defaultMps()));
    }

    @Test
    void speedIsClampedToTheModelRange() {
        Eta crawling = eta.estimate(OrderStatus.PICKED_UP, 12.98, LNG, 0.1, ROUTE);
        Eta racing = eta.estimate(OrderStatus.PICKED_UP, 12.98, LNG, 30.0, ROUTE);

        double road = meters(12.98, 12.99) * ROAD;
        assertThat(crawling.seconds()).isEqualTo((long) Math.ceil(road / SPEED.minMps()));
        assertThat(racing.seconds()).isEqualTo((long) Math.ceil(road / SPEED.maxMps()));
    }

    @Test
    void secondsAreRoundedUp() {
        // 1 m straight × 1.3 = 1.3 m at 5 m/s = 0.26 s → 1 s, never 0 while the rider is not there yet
        double oneMetreNorth = 12.99 - 1 / (Geo.EARTH_RADIUS_M * Math.PI / 180);
        assertThat(eta.estimate(OrderStatus.PICKED_UP, oneMetreNorth, LNG, 5.0, ROUTE).seconds()).isEqualTo(1);
    }

    @Test
    void riderAtTheTargetIsZeroTravel() {
        assertThat(eta.estimate(OrderStatus.PICKED_UP, 12.99, LNG, 5.0, ROUTE)).isEqualTo(new Eta(0, Phase.TO_DROPOFF));
        // at the restaurant while READY: only the restaurant → customer leg and the handover are left
        long leg = (long) Math.ceil(meters(12.97, 12.99) * ROAD / 5.0);
        assertThat(eta.estimate(OrderStatus.READY, 12.97, LNG, 5.0, ROUTE))
                .isEqualTo(new Eta(leg + HANDOVER.toSeconds(), Phase.TO_PICKUP));
    }

    @ParameterizedTest
    @EnumSource(value = OrderStatus.class, names = {"PLACED", "ACCEPTED", "DELIVERED", "CANCELLED"})
    void noEtaWithoutARiderOnTheRoad(OrderStatus status) {
        assertThat(eta.estimate(status, 12.98, LNG, 5.0, ROUTE)).isNull();
    }
}
