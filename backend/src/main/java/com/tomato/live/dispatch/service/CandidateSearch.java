package com.tomato.live.dispatch.service;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;

/**
 * Candidate search and ranking of one dispatch round (PRD §3.5 steps 1-2, CONTEXT.md D19(b)). Pure: the Redis / SQL
 * lookups come in through {@link Lookup}, so the rules are unit-tested without infrastructure.
 * <ol>
 *   <li>Radii in order (default 3 → 5 → 8 km). At each radius: nearest riders by GEO position (closest first), the
 *       new ones filtered in ONE SQL query (online, free slot, not in the re-offer cooldown for this order), then
 *       "has pinged" read for the eligible ones in one Redis round trip.</li>
 *   <li>A search whose result is full ({@code COUNT} reached) but yields no eligible pinged rider is repeated with a
 *       larger {@code COUNT} (×4, up to {@code maxCount}): ghosts and full riders take COUNT slots.</li>
 *   <li>The first radius with an eligible <b>pinged</b> rider ends the search: pinged riders, best score first.</li>
 *   <li>D19(b): never-pinged riders (eval-seeded, no {@code ts}) are candidates only when no eligible pinged rider was
 *       found up to the max radius AND the order has been READY for at least {@code unpingedFallbackAfterMs}.
 *       Before that the round ends with {@link NoOfferReason#UNPINGED_RIDERS_ONLY} and the time left.</li>
 *   <li>Nobody eligible: {@link NoOfferReason#NO_RIDER_IN_RADIUS} when GEO had no rider at all within the max radius,
 *       else {@link NoOfferReason#ALL_RIDERS_FULL} (offline, full or in cooldown).</li>
 * </ol>
 * Ranking uses a {@link Scorer} (lower is better; {@link DispatchService} re-ranks with the batching bonus), ties broken by rider
 * id so the order is deterministic.
 */
public final class CandidateSearch {

    /** Why a round made no offer ({@code DISPATCH_RETRY_SCHEDULED.reason}, CONTEXT.md §3). */
    public enum NoOfferReason {
        NO_RIDER_IN_RADIUS, ALL_RIDERS_FULL, UNPINGED_RIDERS_ONLY
    }

    /** A GEO hit: rider id and distance from the restaurant in metres. */
    public record Hit(UUID riderId, double distanceM) {
    }

    /** An eligible rider. {@code pinged}: has really pinged (D19). */
    public record Candidate(UUID riderId, double distanceM, boolean pinged) {
    }

    /** The lookups a search needs (Redis GEO, the SQL eligibility filter, Redis "has pinged"). */
    public interface Lookup {
        /** Nearest riders within {@code radiusM}, closest first, at most {@code count}. */
        List<Hit> nearest(double radiusM, int count);

        /** Of {@code riderIds}, those online with a free slot and not in the re-offer cooldown for this order. */
        Set<UUID> eligible(List<UUID> riderIds);

        /** Of {@code riderIds}, those that have pinged. */
        Set<UUID> pinged(List<UUID> riderIds);
    }

    /** Ranking score, lower is better. Distance, or distance minus the batching bonus. */
    @FunctionalInterface
    public interface Scorer {
        double score(Candidate candidate);
    }

    /** Step 5 ranking: nearest first. */
    public static final Scorer BY_DISTANCE = Candidate::distanceM;

    /**
     * @param radiiKm                 strictly increasing radii, the last one is the max radius
     * @param count                   initial GEOSEARCH COUNT
     * @param maxCount                upper bound of COUNT growth on saturated searches
     * @param unpingedFallbackAfterMs D19(b) waiting time before never-pinged riders become candidates
     */
    public record Settings(List<Double> radiiKm, int count, int maxCount, long unpingedFallbackAfterMs) {
    }

    /**
     * Outcome of a search. {@code ranked} non-empty: try them in order; {@code pinged} tells which kind they are.
     * Empty: {@code reason} says why, and for {@link NoOfferReason#UNPINGED_RIDERS_ONLY} {@code fallbackInMs} is the
     * time until never-pinged riders become candidates.
     */
    public record Result(List<Candidate> ranked, boolean pinged, NoOfferReason reason, long fallbackInMs,
                         int geoHits, int searches) {

        public boolean found() {
            return !ranked.isEmpty();
        }
    }

    private CandidateSearch() {
    }

    public static Result search(Lookup lookup, Settings settings, long readyForMs, Scorer scorer) {
        Set<UUID> seen = new HashSet<>();
        List<Candidate> pinged = new ArrayList<>();
        List<Candidate> neverPinged = new ArrayList<>();
        int searches = 0;
        for (double radiusKm : settings.radiiKm()) {
            // start above what earlier (smaller) radii already returned, so the new ring is actually reached
            int count = Math.min(settings.maxCount(), Math.max(settings.count(), seen.size() + settings.count()));
            while (true) {
                List<Hit> hits = lookup.nearest(radiusKm * 1000.0, count);
                searches++;
                List<Hit> fresh = new ArrayList<>();
                for (Hit h : hits) {
                    if (seen.add(h.riderId())) {
                        fresh.add(h);
                    }
                }
                classify(lookup, fresh, pinged, neverPinged);
                if (!pinged.isEmpty() || hits.size() < count || count >= settings.maxCount()) {
                    break;
                }
                count = Math.min(settings.maxCount(), count * 4);
            }
            if (!pinged.isEmpty()) {
                return new Result(rank(pinged, scorer), true, null, 0, seen.size(), searches);
            }
        }
        if (!neverPinged.isEmpty()) {
            long waitMs = settings.unpingedFallbackAfterMs() - readyForMs;
            if (waitMs <= 0) {
                return new Result(rank(neverPinged, scorer), false, null, 0, seen.size(), searches);
            }
            return new Result(List.of(), false, NoOfferReason.UNPINGED_RIDERS_ONLY, waitMs, seen.size(), searches);
        }
        NoOfferReason reason = seen.isEmpty() ? NoOfferReason.NO_RIDER_IN_RADIUS : NoOfferReason.ALL_RIDERS_FULL;
        return new Result(List.of(), false, reason, 0, seen.size(), searches);
    }

    private static void classify(Lookup lookup, List<Hit> fresh, List<Candidate> pinged, List<Candidate> neverPinged) {
        if (fresh.isEmpty()) {
            return;
        }
        Set<UUID> eligible = lookup.eligible(fresh.stream().map(Hit::riderId).toList());
        List<Hit> eligibleHits = fresh.stream().filter(h -> eligible.contains(h.riderId())).toList();
        if (eligibleHits.isEmpty()) {
            return;
        }
        Set<UUID> hasPinged = lookup.pinged(eligibleHits.stream().map(Hit::riderId).toList());
        for (Hit h : eligibleHits) {
            boolean p = hasPinged.contains(h.riderId());
            (p ? pinged : neverPinged).add(new Candidate(h.riderId(), h.distanceM(), p));
        }
    }

    static List<Candidate> rank(List<Candidate> candidates, Scorer scorer) {
        return candidates.stream()
                .sorted(Comparator.comparingDouble(scorer::score).thenComparing(Candidate::riderId))
                .toList();
    }
}
