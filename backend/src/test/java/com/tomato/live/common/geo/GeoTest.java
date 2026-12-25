package com.tomato.live.common.geo;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.within;

import java.util.Random;
import org.junit.jupiter.api.Test;

class GeoTest {

    @Test
    void distanceOfKnownPoints() {
        assertThat(Geo.distanceMeters(12.97, 77.59, 12.97, 77.59)).isZero();
        // 0.02° of latitude on a 6 371 008.8 m sphere
        assertThat(Geo.distanceMeters(12.97, 77.59, 12.99, 77.59)).isCloseTo(2_223.9, within(0.5));
        // symmetric
        assertThat(Geo.distanceMeters(12.97, 77.59, 13.01, 77.65))
                .isCloseTo(Geo.distanceMeters(13.01, 77.65, 12.97, 77.59), within(1e-6));
        // Bengaluru → Chennai is roughly 290 km in a straight line
        assertThat(Geo.distanceMeters(12.9716, 77.5946, 13.0827, 80.2707)).isBetween(285_000.0, 295_000.0);
    }

    @Test
    void randomPointAroundStaysInTheRing() {
        Random random = new Random(42);
        for (int i = 0; i < 2_000; i++) {
            Geo.Point p = Geo.randomPointAround(12.97, 77.59, 1_000, 4_000, random);
            double d = Geo.distanceMeters(12.97, 77.59, p.lat(), p.lng());
            assertThat(d).as("iteration %d", i).isBetween(1_000 * 0.995, 4_000 * 1.005);
        }
    }

    @Test
    void randomPointAroundClampsAndWraps() {
        Random random = new Random(7);
        for (int i = 0; i < 500; i++) {
            Geo.Point p = Geo.randomPointAround(89.999, 179.999, 1_000, 4_000, random);
            assertThat(p.lat()).isBetween(-90.0, 90.0);
            assertThat(p.lng()).isBetween(-180.0, 180.0);
        }
    }

    @Test
    void bearingsFollowTheCompass() {
        Geo.Point from = new Geo.Point(12.97, 77.59);
        assertThat(Geo.bearingDegrees(from, new Geo.Point(13.0, 77.59))).isCloseTo(0, within(0.1));
        assertThat(Geo.bearingDegrees(from, new Geo.Point(12.97, 77.62))).isCloseTo(90, within(0.1));
        assertThat(Geo.bearingDegrees(from, new Geo.Point(12.94, 77.59))).isCloseTo(180, within(0.1));
        assertThat(Geo.bearingDegrees(from, new Geo.Point(12.97, 77.56))).isCloseTo(270, within(0.1));
        assertThat(Geo.bearingDifference(350, 10)).isCloseTo(20, within(1e-9));
        assertThat(Geo.bearingDifference(10, 190)).isCloseTo(180, within(1e-9));
    }
}
