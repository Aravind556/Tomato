package com.tomato.live.riders.repository;

import static org.assertj.core.api.Assertions.assertThat;

import com.tomato.live.riders.repository.LocationStore.SweptRider;
import java.time.Duration;
import java.util.UUID;
import org.junit.jupiter.api.Test;

/** Pure parts of the D19 never-pinged handling in {@link LocationStore} (the Redis side is in the ITs). */
class LocationStoreTest {

    private static final UUID ID = UUID.randomUUID();
    private static final long SCORE = 1_766_400_540_000L; // shifted deadline for a seeded rider
    private static final long SEEDED_AT = 1_766_400_000_000L;

    @Test
    void aSeededRiderWithoutTsIsNeverPingedAndReportsItsSeedTimeNotTheShiftedScore() {
        assertThat(SweptRider.of(ID, SCORE, false, SEEDED_AT)).isEqualTo(new SweptRider(ID, SEEDED_AT, true));
    }

    @Test
    void aSeededRiderThatPingedReportsTheScoreWhichIsItsLastPing() {
        // seeded_at stays in the hash after the first ping: "has pinged" is ts only
        assertThat(SweptRider.of(ID, SCORE, true, SEEDED_AT)).isEqualTo(new SweptRider(ID, SCORE, false));
    }

    @Test
    void aRiderWithNeitherTsNorSeededAtIsNotNeverPinged() {
        // e.g. an expired hash or a liveness entry written without a hash: the score is all we know
        assertThat(SweptRider.of(ID, SCORE, false, null)).isEqualTo(new SweptRider(ID, SCORE, false));
        assertThat(SweptRider.of(ID, SCORE, true, null)).isEqualTo(new SweptRider(ID, SCORE, false));
    }

    @Test
    void theSeededHashOutlivesTheLatestPossibleSweepAndNeverLivesLessThanAPingedOne() {
        Duration hashTtl = Duration.ofMinutes(10);
        Duration offline = Duration.ofSeconds(60);
        Duration sweep = Duration.ofSeconds(5);
        assertThat(LocationStore.seedHashTtl(hashTtl, Duration.ofMinutes(10), offline, sweep))
                .as("default: 10 min window + 60 s recovery grace + 5 s tick + 1 min margin")
                .isEqualTo(Duration.ofMinutes(12).plusSeconds(5));
        assertThat(LocationStore.seedHashTtl(hashTtl, Duration.ofMinutes(30), offline, sweep))
                .isEqualTo(Duration.ofMinutes(32).plusSeconds(5));
        assertThat(LocationStore.seedHashTtl(Duration.ofHours(1), Duration.ofSeconds(60), offline, sweep))
                .as("short window: the normal hash TTL when it is longer").isEqualTo(Duration.ofHours(1));
        assertThat(LocationStore.SEED_HASH_TTL_MARGIN).isEqualTo(Duration.ofMinutes(1));
    }
}
