package com.tomato.live.riders.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.within;

import com.tomato.live.common.config.AppProperties;
import com.tomato.live.common.geo.Geo;
import org.junit.jupiter.api.Test;

/** The speed EWMA (PRD §3.6), the reference {@code ping.lua} is checked against in {@code RiderLocationIT}. */
class SpeedModelTest {

    private static final double EPS = 1e-12;
    private final SpeedModel model = SpeedModel.of(AppProperties.Riders.DEFAULTS); // alpha 0.3, 10/35/20 km/h

    @Test
    void defaultsComeFromThePrdInMetresPerSecond() {
        assertThat(model.alpha()).isEqualTo(0.3);
        assertThat(model.minMps()).isCloseTo(10 / 3.6, within(EPS));
        assertThat(model.maxMps()).isCloseTo(35 / 3.6, within(EPS));
        assertThat(model.defaultMps()).isCloseTo(20 / 3.6, within(EPS));
    }

    @Test
    void firstSampleIsTheEwmaThenItIsWeighted() {
        double first = model.next(null, 5.0);
        assertThat(first).isEqualTo(5.0);
        double second = model.next(first, 8.0);
        assertThat(second).isCloseTo(0.3 * 8.0 + 0.7 * 5.0, within(EPS));
        double third = model.next(second, 6.0);
        assertThat(third).isCloseTo(0.3 * 6.0 + 0.7 * second, within(EPS));
    }

    @Test
    void samplesAreClampedSoTheEwmaStaysInTheEtaRange() {
        assertThat(model.next(null, 0.0)).as("standing still").isCloseTo(10 / 3.6, within(EPS));
        assertThat(model.next(null, 100.0)).as("GPS jump").isCloseTo(35 / 3.6, within(EPS));
        double ewma = model.next(null, 100.0);
        for (int i = 0; i < 50; i++) {
            ewma = model.next(ewma, i % 2 == 0 ? 0.0 : 1_000.0);
            assertThat(ewma).isBetween(model.minMps(), model.maxMps());
        }
    }

    @Test
    void noSampleKeepsTheEwmaOrStartsAtTheDefault() {
        assertThat(model.next(null, null)).isCloseTo(20 / 3.6, within(EPS));
        assertThat(model.next(7.5, null)).isEqualTo(7.5);
    }

    @Test
    void alphaOneTracksTheLatestSample() {
        SpeedModel instant = new SpeedModel(1.0, 1, 100, 5);
        assertThat(instant.next(3.0, 42.0)).isEqualTo(42.0);
    }

    @Test
    void derivedSampleIsDistanceOverTimeWithinTheGap() {
        double d = Geo.distanceMeters(12.9716, 77.5946, 12.9726, 77.5946);
        assertThat(SpeedModel.derivedSample(12.9716, 77.5946, 1_000L, 12.9726, 77.5946, 21_000L, 60_000))
                .isCloseTo(d / 20.0, within(EPS));
        assertThat(SpeedModel.derivedSample(null, 77.5946, 1_000L, 12.9726, 77.5946, 21_000L, 60_000)).isNull();
        assertThat(SpeedModel.derivedSample(12.9716, 77.5946, null, 12.9726, 77.5946, 21_000L, 60_000)).isNull();
        assertThat(SpeedModel.derivedSample(12.9716, 77.5946, 21_000L, 12.9726, 77.5946, 21_000L, 60_000))
                .as("no time passed").isNull();
        assertThat(SpeedModel.derivedSample(12.9716, 77.5946, 1_000L, 12.9726, 77.5946, 61_001L, 60_000))
                .as("gap longer than the offline window").isNull();
        assertThat(SpeedModel.derivedSample(12.9716, 77.5946, 1_000L, 12.9726, 77.5946, 61_000L, 60_000))
                .as("gap exactly the window").isNotNull();
    }
}
