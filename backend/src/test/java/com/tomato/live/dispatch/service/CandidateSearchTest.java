package com.tomato.live.dispatch.service;

import static org.assertj.core.api.Assertions.assertThat;

import com.tomato.live.dispatch.service.CandidateSearch.Candidate;
import com.tomato.live.dispatch.service.CandidateSearch.Hit;
import com.tomato.live.dispatch.service.CandidateSearch.NoOfferReason;
import com.tomato.live.dispatch.service.CandidateSearch.Result;
import com.tomato.live.dispatch.service.CandidateSearch.Settings;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import org.junit.jupiter.api.Test;

/** Candidate search and D19(b) ranking (PRD §3.5, CONTEXT.md D19), without Redis or Postgres. */
class CandidateSearchTest {

    private static final Settings SETTINGS = new Settings(List.of(3.0, 5.0, 8.0), 50, 400, 15_000);

    /** An in-memory world: riders with a distance, eligibility and "has pinged"; records the GEO calls. */
    private static final class World implements CandidateSearch.Lookup {
        private final List<Hit> riders = new ArrayList<>();
        private final Set<UUID> ineligible = new HashSet<>();
        private final Set<UUID> pinged = new HashSet<>();
        private final List<double[]> geoCalls = new ArrayList<>(); // {radiusM, count}

        UUID add(double distanceM, boolean eligible, boolean hasPinged) {
            UUID id = UUID.randomUUID();
            riders.add(new Hit(id, distanceM));
            if (!eligible) {
                ineligible.add(id);
            }
            if (hasPinged) {
                pinged.add(id);
            }
            return id;
        }

        @Override
        public List<Hit> nearest(double radiusM, int count) {
            geoCalls.add(new double[] {radiusM, count});
            return riders.stream().filter(h -> h.distanceM() <= radiusM)
                    .sorted(Comparator.comparingDouble(Hit::distanceM)).limit(count).toList();
        }

        @Override
        public Set<UUID> eligible(List<UUID> riderIds) {
            Set<UUID> out = new HashSet<>(riderIds);
            out.removeAll(ineligible);
            return out;
        }

        @Override
        public Set<UUID> pinged(List<UUID> riderIds) {
            Set<UUID> out = new HashSet<>(riderIds);
            out.retainAll(pinged);
            return out;
        }
    }

    private static Result search(World w, long readyForMs) {
        return CandidateSearch.search(w, SETTINGS, readyForMs, CandidateSearch.BY_DISTANCE);
    }

    @Test
    void nearestEligiblePingedRiderFirst() {
        World w = new World();
        UUID far = w.add(2_500, true, true);
        UUID near = w.add(800, true, true);
        w.add(300, false, true); // full / offline / in cooldown

        Result r = search(w, 0);

        assertThat(r.found()).isTrue();
        assertThat(r.pinged()).isTrue();
        assertThat(r.ranked()).extracting(Candidate::riderId).containsExactly(near, far);
        assertThat(w.geoCalls).hasSize(1).first().satisfies(c -> assertThat(c[0]).isEqualTo(3_000));
    }

    @Test
    void radiusGrowsThreeFiveEightUntilAPingedRiderIsFound() {
        World w = new World();
        UUID at7km = w.add(7_000, true, true);

        Result r = search(w, 0);

        assertThat(r.ranked()).extracting(Candidate::riderId).containsExactly(at7km);
        assertThat(w.geoCalls).extracting(c -> c[0]).containsExactly(3_000.0, 5_000.0, 8_000.0);
    }

    @Test
    void ridersBeyondTheMaxRadiusAreNeverOffered() {
        World w = new World();
        w.add(9_000, true, true);

        Result r = search(w, 60_000);

        assertThat(r.found()).isFalse();
        assertThat(r.reason()).isEqualTo(NoOfferReason.NO_RIDER_IN_RADIUS);
        assertThat(r.geoHits()).isZero();
    }

    @Test
    void d19PingedRiderBeatsANearerNeverPingedRider() {
        World w = new World();
        w.add(100, true, false);
        UUID pinged = w.add(6_000, true, true);

        Result r = search(w, 60_000); // even long after the fallback delay

        assertThat(r.pinged()).isTrue();
        assertThat(r.ranked()).extracting(Candidate::riderId).containsExactly(pinged);
    }

    @Test
    void d19NeverPingedRidersWaitForTheFallbackDelay() {
        World w = new World();
        w.add(100, true, false);

        Result early = search(w, 4_000);

        assertThat(early.found()).isFalse();
        assertThat(early.reason()).isEqualTo(NoOfferReason.UNPINGED_RIDERS_ONLY);
        assertThat(early.fallbackInMs()).isEqualTo(11_000);
    }

    @Test
    void d19NeverPingedRidersAreTheFallbackOnceTheOrderWaitedLongEnough() {
        World w = new World();
        UUID a = w.add(1_000, true, false);
        UUID b = w.add(4_000, true, false);

        Result r = search(w, 15_000);

        assertThat(r.found()).isTrue();
        assertThat(r.pinged()).isFalse();
        assertThat(r.ranked()).extracting(Candidate::riderId).containsExactly(a, b);
        assertThat(r.ranked()).allSatisfy(c -> assertThat(c.pinged()).isFalse());
    }

    @Test
    void ridersInRangeButNoneEligibleIsAllRidersFull() {
        World w = new World();
        w.add(500, false, true);
        w.add(1_500, false, false);

        Result r = search(w, 60_000);

        assertThat(r.found()).isFalse();
        assertThat(r.reason()).isEqualTo(NoOfferReason.ALL_RIDERS_FULL);
        assertThat(r.geoHits()).isEqualTo(2);
    }

    @Test
    void noRiderAtAllIsNoRiderInRadius() {
        Result r = search(new World(), 60_000);

        assertThat(r.reason()).isEqualTo(NoOfferReason.NO_RIDER_IN_RADIUS);
        assertThat(r.searches()).isEqualTo(3);
    }

    @Test
    void aSearchSaturatedWithIneligibleRidersIsRepeatedWithALargerCount() {
        World w = new World();
        for (int i = 0; i < 120; i++) {
            w.add(100 + i, false, true); // 120 full riders closest to the restaurant
        }
        UUID free = w.add(2_000, true, true);

        Result r = search(w, 0);

        assertThat(r.ranked()).extracting(Candidate::riderId).containsExactly(free);
        assertThat(w.geoCalls).extracting(c -> (int) c[1]).containsExactly(50, 200);
        assertThat(w.geoCalls).allSatisfy(c -> assertThat(c[0]).isEqualTo(3_000));
    }

    @Test
    void countGrowthStopsAtTheMaximum() {
        World w = new World();
        for (int i = 0; i < 1_000; i++) {
            w.add(10 + i, false, true);
        }

        Result r = search(w, 0);

        assertThat(r.found()).isFalse();
        assertThat(w.geoCalls).allSatisfy(c -> assertThat((int) c[1]).isLessThanOrEqualTo(400));
        assertThat(r.reason()).isEqualTo(NoOfferReason.ALL_RIDERS_FULL);
    }

    @Test
    void largerRadiiStartAboveWhatSmallerOnesReturned() {
        World w = new World();
        for (int i = 0; i < 30; i++) {
            w.add(100 + i, false, true); // inside 3 km, all ineligible
        }
        UUID free = w.add(4_000, true, true);

        Result r = search(w, 0);

        assertThat(r.ranked()).extracting(Candidate::riderId).containsExactly(free);
        // second radius asks for seen (30) + count (50) = 80, so the new ring is reached
        assertThat(w.geoCalls).extracting(c -> (int) c[1]).containsExactly(50, 80);
    }

    @Test
    void tiesAreBrokenByRiderIdSoRankingIsDeterministic() {
        UUID a = UUID.fromString("00000000-0000-0000-0000-000000000001");
        UUID b = UUID.fromString("00000000-0000-0000-0000-000000000002");
        List<Candidate> ranked = CandidateSearch.rank(
                List.of(new Candidate(b, 500, true), new Candidate(a, 500, true)), CandidateSearch.BY_DISTANCE);
        assertThat(ranked).extracting(Candidate::riderId).containsExactly(a, b);
    }

    @Test
    void obsoleteJobsAreRecognised() {
        UUID rider = UUID.randomUUID();
        assertThat(DispatchService.obsoleteReason("READY", null, false)).isNull();
        assertThat(DispatchService.obsoleteReason("READY", rider, false)).isEqualTo("assigned");
        assertThat(DispatchService.obsoleteReason("READY", null, true)).isEqualTo("offer_pending");
        assertThat(DispatchService.obsoleteReason("CANCELLED", null, false)).isEqualTo("not_ready");
        assertThat(DispatchService.obsoleteReason("ACCEPTED", null, false)).isEqualTo("not_ready");
    }
}
