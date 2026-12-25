package com.tomato.live.dispatch.service;

import static org.assertj.core.api.Assertions.assertThat;

import com.tomato.live.common.config.AppProperties;
import com.tomato.live.common.geo.Geo;
import com.tomato.live.dispatch.service.BatchMatcher.Carried;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;

/** The batching rules of PRD §3.9: pickup within 500 m, dropoffs within 45°, detour at most 2 km. */
class BatchMatcherTest {

    private static final Geo.Point SHOP = at(0, 0);

    private final BatchMatcher matcher = new BatchMatcher(new AppProperties.Batching(true, 500, 45, 2_000, 1_500));

    /** A point this many metres north / east of the shop. */
    private static Geo.Point at(double northM, double eastM) {
        return new Geo.Point(12.97 + northM / 111_195.0,
                77.59 + eastM / (111_195.0 * Math.cos(Math.toRadians(12.97))));
    }

    private static Carried waiting(Geo.Point pickup, Geo.Point dropoff) {
        return new Carried(UUID.randomUUID(), false, pickup, dropoff);
    }

    private static Carried onBoard(Geo.Point pickup, Geo.Point dropoff) {
        return new Carried(UUID.randomUUID(), true, pickup, dropoff);
    }

    @Test
    void sameShopSameDirectionMatches() {
        Carried c = waiting(SHOP, at(3_000, 0));
        assertThat(matcher.match(SHOP, at(3_300, 200), 400, List.of(c))).contains(c.orderId());
    }

    @Test
    void aFartherDropoffOnTheSameRoadIsNoDetour() {
        Carried c = waiting(SHOP, at(1_000, 0));
        assertThat(matcher.match(SHOP, at(6_000, 0), 400, List.of(c))).contains(c.orderId());
    }

    @Test
    void aRiderCarryingNothingIsNotBatched() {
        assertThat(matcher.match(SHOP, at(3_000, 0), 400, List.of())).isEmpty();
    }

    @Test
    void aPickupTooFarFromTheCarriedPickupDoesNotMatch() {
        assertThat(matcher.match(SHOP, at(3_000, 0), 0, List.of(waiting(at(-450, 0), at(3_000, 0))))).isNotEmpty();
        assertThat(matcher.match(SHOP, at(3_000, 0), 0, List.of(waiting(at(-550, 0), at(3_000, 0))))).isEmpty();
    }

    @Test
    void oncePickedUpTheRidersOwnDistanceCounts() {
        Carried c = onBoard(at(-5_000, 0), at(3_000, 0));
        assertThat(matcher.match(SHOP, at(3_000, 0), 450, List.of(c))).contains(c.orderId());
        assertThat(matcher.match(SHOP, at(3_000, 0), 550, List.of(c))).isEmpty();
    }

    @Test
    void aDifferentDirectionDoesNotMatch() {
        Carried north = waiting(SHOP, at(1_000, 0));
        assertThat(matcher.match(SHOP, at(1_000, 900), 0, List.of(north))).as("about 42°").isNotEmpty();
        assertThat(matcher.match(SHOP, at(1_000, 1_100), 0, List.of(north))).as("about 48°").isEmpty();
        assertThat(matcher.match(SHOP, at(-1_000, 0), 0, List.of(north))).as("opposite").isEmpty();
    }

    @Test
    void aLongDetourDoesNotMatchEvenWithinTheAngle() {
        // 40° apart, 6 km out each: the dropoffs are about 4.1 km from each other
        Geo.Point other = at(6_000 * Math.cos(Math.toRadians(40)), 6_000 * Math.sin(Math.toRadians(40)));
        assertThat(matcher.match(SHOP, other, 0, List.of(waiting(SHOP, at(6_000, 0))))).isEmpty();
    }

    @Test
    void everyCarriedOrderMustFit() {
        Carried north = waiting(SHOP, at(3_000, 0));
        Carried south = waiting(SHOP, at(-3_000, 0));
        assertThat(matcher.match(SHOP, at(3_000, 0), 0, List.of(north, south))).isEmpty();
    }
}
