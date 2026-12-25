package com.tomato.live.riders.repository;

import com.tomato.live.riders.entity.Rider;
import java.util.Collection;
import java.util.List;
import java.util.StringJoiner;
import java.util.UUID;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/**
 * {@code riders}. Presence ({@code online}) is written only by the batched presence statements below
 * (CONTEXT.md D17): one conditional UPDATE per batch of ids, never one per ping or per rider. Id batches are
 * passed as one Postgres array literal ({@link #uuidArray}) so every batch size uses the same statement.
 */
public interface RiderRepository extends JpaRepository<Rider, UUID> {

    /**
     * Came-online flush: marks the given riders online. Riders already online are not touched; unknown ids
     * (a ghost from a stale token) simply match nothing. Returns the number of riders that changed.
     */
    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Query(value = """
            UPDATE riders SET online = true, last_seen_at = statement_timestamp()
            WHERE id IN (SELECT id FROM riders WHERE id = ANY(CAST(:ids AS uuid[])) AND NOT online
                         ORDER BY id FOR NO KEY UPDATE)
              AND NOT online
            """, nativeQuery = true)
    int markOnline(String ids);

    /*
     * Every batch statement locks its rider rows in id order first (subselect ... ORDER BY id FOR NO KEY UPDATE),
     * so two overlapping batches (flush vs sweep vs reconcile, or two instances) always take the row locks in
     * the same order and cannot deadlock. The state condition (online / NOT online, and reconcile's quiet guard)
     * is in the subselect too, so rows the UPDATE would skip anyway are not locked (no needless waits on riders
     * another batch is flipping), and it is repeated in the outer WHERE, so it is re-checked on the newest row
     * version after a lock wait (READ COMMITTED EvalPlanQual).
     *
     * The two offline statements return the ids THIS statement flipped (RETURNING), so RIDER_WENT_OFFLINE is
     * logged only for real transitions (a concurrent sweep / reconcile / second instance waits on the row lock,
     * then re-checks "AND online" and returns nothing). Spring Data's @Modifying can only return a row count,
     * so these are plain native queries (same pattern as OrderRepository.insertIfAbsent's INSERT … RETURNING),
     * MANDATORY because they must run inside the caller's offline transaction, after its order locks.
     */

    /** Offline sweep (and the came-online flush re-check): marks the riders offline; returns the ids flipped. */
    @Transactional(propagation = Propagation.MANDATORY)
    @Query(value = """
            UPDATE riders SET online = false
            WHERE id IN (SELECT id FROM riders WHERE id = ANY(CAST(:ids AS uuid[])) AND online
                         ORDER BY id FOR NO KEY UPDATE)
              AND online
            RETURNING id
            """, nativeQuery = true)
    List<UUID> markOffline(String ids);

    /**
     * Reconcile: like {@link #markOffline} but skips riders that came online within the last {@code quietMs}
     * (DB clock). {@code last_seen_at} is written only when a rider comes online (flush, eval), so a fresh value
     * means "just came online" and Redis may simply not show it yet: e.g. eval commits its riders online and
     * seeds Redis after the commit; a reconcile reading Postgres then Redis in between must not flip them.
     */
    @Transactional(propagation = Propagation.MANDATORY)
    @Query(value = """
            UPDATE riders SET online = false
            WHERE id IN (SELECT id FROM riders
                         WHERE id = ANY(CAST(:ids AS uuid[])) AND online
                           AND (last_seen_at IS NULL
                                OR last_seen_at < statement_timestamp() - CAST(:quietMs AS bigint) * interval '1 millisecond')
                         ORDER BY id FOR NO KEY UPDATE)
              AND online
              AND (last_seen_at IS NULL
                   OR last_seen_at < statement_timestamp() - CAST(:quietMs AS bigint) * interval '1 millisecond')
            RETURNING id
            """, nativeQuery = true)
    List<UUID> markOfflineIfQuiet(String ids, long quietMs);

    // ------------------------------------------------------------------ dispatch (step 5)
    /*
     * Capacity is reserved when an offer is made (pending_offers + 1, CONTEXT.md D3) and moved to active_load when it
     * is accepted. Every statement is conditional and its row count is checked by the caller; the CHECK constraint
     * riders_capacity_chk is the database's own guard behind them. Releases carry "> 0" guards so a counter that
     * drifted (e.g. a hand-made fixture) is reported by the caller instead of failing a whole sweep on the CHECK.
     */

    /**
     * Candidate filter of a dispatch round, ONE statement: of {@code ids} (GEO hits, possibly ghosts), the riders that
     * are online with a free slot and did not decline / let expire an offer for this order within the last
     * {@code cooldownMs} (DB clock; measured from the decline, or from the expiry).
     */
    @Query(value = """
            SELECT r.id FROM riders r
             WHERE r.id = ANY(CAST(:ids AS uuid[]))
               AND r.online
               AND r.active_load + r.pending_offers < r.capacity
               AND NOT EXISTS (
                   SELECT 1 FROM offers f
                    WHERE f.order_id = :orderId AND f.rider_id = r.id AND f.status IN ('DECLINED', 'EXPIRED')
                      AND COALESCE(f.responded_at, f.expires_at)
                          > statement_timestamp() - CAST(:cooldownMs AS bigint) * interval '1 millisecond')
            """, nativeQuery = true)
    List<UUID> findEligible(String ids, UUID orderId, long cooldownMs);

    /** Offer made: reserves a slot. 0 rows = offline or full by now (try the next candidate). */
    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Query(value = """
            UPDATE riders SET pending_offers = pending_offers + 1
             WHERE id = :riderId AND online AND active_load + pending_offers < capacity
            """, nativeQuery = true)
    int reserveOffer(UUID riderId);

    /** Offer accepted: the reserved slot becomes an active order. 0 rows = no reservation to move (at capacity). */
    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Query(value = """
            UPDATE riders SET pending_offers = pending_offers - 1, active_load = active_load + 1
             WHERE id = :riderId AND pending_offers > 0 AND active_load < capacity
            """, nativeQuery = true)
    int moveReservationToActive(UUID riderId);

    /** Offer declined / cancelled: gives the reserved slot back. 0 rows = nothing was reserved (drift). */
    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Query(value = "UPDATE riders SET pending_offers = pending_offers - 1 WHERE id = :riderId AND pending_offers > 0",
            nativeQuery = true)
    int releaseReservation(UUID riderId);

    /** Order delivered / cancelled after assignment: frees the active slot. 0 rows = nothing to free (drift). */
    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Query(value = "UPDATE riders SET active_load = active_load - 1 WHERE id = :riderId AND active_load > 0",
            nativeQuery = true)
    int releaseActive(UUID riderId);

    /** A rider's {@code pending_offers} as locked by {@link #lockReservations}. */
    interface Reservations {
        UUID getId();

        int getPendingOffers();
    }

    /**
     * Expiry sweeper: locks the riders of a batch of expired offers in id order (no batch-vs-batch deadlock, same
     * pattern as the presence statements) and returns their current {@code pending_offers}.
     */
    @Transactional(propagation = Propagation.MANDATORY)
    @Query(value = """
            SELECT id AS "id", pending_offers AS "pendingOffers" FROM riders
             WHERE id = ANY(CAST(:ids AS uuid[])) ORDER BY id FOR NO KEY UPDATE
            """, nativeQuery = true)
    List<Reservations> lockReservations(String ids);

    /**
     * Expiry sweeper: gives back one reserved slot per occurrence of a rider id in {@code idsWithRepeats} (a rider
     * may lose several offers in one batch), never below 0. The rows are already locked by
     * {@link #lockReservations}, which the caller uses to report any shortfall.
     */
    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Query(value = """
            UPDATE riders r SET pending_offers = r.pending_offers - LEAST(r.pending_offers, c.n)
              FROM (SELECT t.id, count(*) AS n FROM unnest(CAST(:idsWithRepeats AS uuid[])) AS t(id) GROUP BY t.id) c
             WHERE r.id = c.id
            """, nativeQuery = true)
    int releaseReservations(String idsWithRepeats);

    /** Ids of every rider Postgres considers online (reconcile). */
    @Query(value = "SELECT id FROM riders WHERE online", nativeQuery = true)
    List<UUID> findOnlineIds();

    /** Riders that could take an order now: online with a free slot (surge supply). */
    @Query(value = "SELECT id FROM riders WHERE online AND active_load + pending_offers < capacity",
            nativeQuery = true)
    List<UUID> findFreeIds();

    /**
     * One page of rider ids after {@code afterId} in id order (keyset paging; the {@code rider:{id}:orders} repair
     * walks the whole table this way, one page per call).
     */
    @Query(value = "SELECT id FROM riders WHERE id > :afterId ORDER BY id LIMIT :limit", nativeQuery = true)
    List<UUID> findIdsAfter(UUID afterId, int limit);

    /** {@code {id,id,...}}: a Postgres array literal for {@code CAST(:ids AS uuid[])}. */
    static String uuidArray(Collection<UUID> ids) {
        StringJoiner joiner = new StringJoiner(",", "{", "}");
        ids.forEach(id -> joiner.add(id.toString()));
        return joiner.toString();
    }
}
