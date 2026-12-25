package com.tomato.live.dispatch.repository;

import com.tomato.live.dispatch.entity.Offer;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/**
 * {@code offers}. Rows are created only by {@link #insertPending} and change only through the conditional statements
 * below (CLAUDE.md §4: {@code Offer} is {@code @Immutable}); every caller checks the row count. Expiry decisions use
 * {@code statement_timestamp()} (CONTEXT.md §5), so accept and the sweeper agree on the DB clock and the row lock
 * lets exactly one of them win at the boundary. Times leave SQL as epoch milliseconds ({@code *Ms}).
 * <p>
 * Lock order (CONTEXT.md §5): callers lock the order row first ({@code OrderRepository.lockForDispatch}), then touch
 * offers, then riders. The expiry sweeper takes no order lock: it locks offers, then riders, and only inserts
 * {@code order_events} (whose FK check takes KEY SHARE on the order, which never conflicts with the
 * {@code FOR NO KEY UPDATE} order locks, D9).
 */
public interface OfferRepository extends JpaRepository<Offer, UUID> {

    /** A freshly inserted offer: its id and {@code expires_at} (epoch ms, DB clock). */
    interface NewOffer {
        UUID getId();

        long getExpiresAtMs();
    }

    /**
     * A new PENDING offer expiring {@code ttlMs} after this statement (DB clock). The partial unique index
     * {@code offers_one_pending_per_order_uq} refuses a second live offer for the order. Returns the new id and its
     * {@code expires_at} (one row), so the caller needs no second read.
     * {@code batchWith}: the carried order's id as text, or empty for an offer that is not batched.
     */
    @Transactional(propagation = Propagation.MANDATORY)
    @Query(value = """
            INSERT INTO offers (order_id, rider_id, status, distance_m, batched, batch_with_order_id, expires_at)
            VALUES (:orderId, :riderId, 'PENDING', :distanceM, :batchWith <> '', CAST(NULLIF(:batchWith, '') AS uuid),
                    statement_timestamp() + CAST(:ttlMs AS bigint) * interval '1 millisecond')
            RETURNING id AS "id", CAST(FLOOR(EXTRACT(EPOCH FROM expires_at) * 1000) AS bigint) AS "expiresAtMs"
            """, nativeQuery = true)
    List<NewOffer> insertPending(UUID orderId, UUID riderId, int distanceM, String batchWith, long ttlMs);

    /** True when the order has a PENDING offer (expired or not: an expired one is the sweeper's to settle). */
    @Query(value = "SELECT EXISTS (SELECT 1 FROM offers WHERE order_id = :orderId AND status = 'PENDING')",
            nativeQuery = true)
    boolean existsPendingForOrder(UUID orderId);

    /** True when the order has a live offer: PENDING and not past {@code expires_at} (order JSON: OFFERED). */
    @Query(value = """
            SELECT EXISTS (SELECT 1 FROM offers
                            WHERE order_id = :orderId AND status = 'PENDING' AND expires_at > statement_timestamp())
            """, nativeQuery = true)
    boolean existsLivePendingForOrder(UUID orderId);

    /** PENDING → ACCEPTED, only for its rider and only before it expires (DB clock). 0 rows → caller re-reads. */
    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Query(value = """
            UPDATE offers SET status = 'ACCEPTED', responded_at = statement_timestamp()
             WHERE id = :offerId AND rider_id = :riderId AND status = 'PENDING'
               AND expires_at > statement_timestamp()
            """, nativeQuery = true)
    int accept(UUID offerId, UUID riderId);

    /**
     * PENDING → DECLINED by its rider, only before it expires (DB clock), like {@link #accept}: an offer past
     * {@code expires_at} is the sweeper's to settle as EXPIRED, so a timed-out offer never becomes DECLINED (and
     * the caller answers 409 {@code OFFER_EXPIRED}). 0 rows → caller re-reads.
     */
    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Query(value = """
            UPDATE offers SET status = 'DECLINED', responded_at = statement_timestamp()
             WHERE id = :offerId AND rider_id = :riderId AND status = 'PENDING'
               AND expires_at > statement_timestamp()
            """, nativeQuery = true)
    int decline(UUID offerId, UUID riderId);

    /** An offer settled by a statement that returns it (cancel / expiry). */
    interface SettledOffer {
        UUID getId();

        UUID getOrderId();

        UUID getRiderId();

        long getExpiresAtMs();
    }

    /** Order cancelled: its PENDING offer (at most one) → CANCELLED. Runs under the order lock of the status change. */
    @Transactional(propagation = Propagation.MANDATORY)
    @Query(value = """
            UPDATE offers SET status = 'CANCELLED', responded_at = statement_timestamp()
             WHERE order_id = :orderId AND status = 'PENDING'
            RETURNING id AS "id", order_id AS "orderId", rider_id AS "riderId",
                      CAST(FLOOR(EXTRACT(EPOCH FROM expires_at) * 1000) AS bigint) AS "expiresAtMs"
            """, nativeQuery = true)
    List<SettledOffer> cancelPendingForOrder(UUID orderId);

    /**
     * Expiry sweeper: ONE statement expires up to {@code limit} PENDING offers past {@code expires_at} (DB clock),
     * oldest first. Rows locked by a concurrent accept are skipped ({@code SKIP LOCKED}) and picked up by a later
     * sweep if that accept rolls back; a row the accept already moved fails the re-checked {@code status = 'PENDING'}.
     * So accept and expiry never both win.
     */
    @Transactional(propagation = Propagation.MANDATORY)
    @Query(value = """
            UPDATE offers SET status = 'EXPIRED'
             WHERE id IN (SELECT id FROM offers
                           WHERE status = 'PENDING' AND expires_at <= statement_timestamp()
                           ORDER BY expires_at LIMIT :limit
                           FOR NO KEY UPDATE SKIP LOCKED)
               AND status = 'PENDING' AND expires_at <= statement_timestamp()
            RETURNING id AS "id", order_id AS "orderId", rider_id AS "riderId",
                      CAST(FLOOR(EXTRACT(EPOCH FROM expires_at) * 1000) AS bigint) AS "expiresAtMs"
            """, nativeQuery = true)
    List<SettledOffer> expireDue(int limit);

    /** The ACCEPTED offer of {@code riderId} for the order (at most one, partial unique index). */
    @Query(value = "SELECT id FROM offers WHERE order_id = :orderId AND rider_id = :riderId AND status = 'ACCEPTED'",
            nativeQuery = true)
    List<UUID> findAcceptedOfferId(UUID orderId, UUID riderId);

    /** A live offer as shown to its rider ({@code GET /api/riders/{id}/offers}). */
    interface LiveOffer {
        UUID getOfferId();

        UUID getOrderId();

        long getExpiresAtMs();

        Integer getDistanceM();

        boolean getBatched();

        UUID getBatchWith();

        double getPickupLat();

        double getPickupLng();

        double getDropoffLat();

        double getDropoffLng();
    }

    /** The rider's PENDING, unexpired offers (DB clock), oldest first. Index {@code offers_rider_status_idx}. */
    @Query(value = """
            SELECT f.id AS "offerId", f.order_id AS "orderId",
                   CAST(FLOOR(EXTRACT(EPOCH FROM f.expires_at) * 1000) AS bigint) AS "expiresAtMs",
                   f.distance_m AS "distanceM", f.batched AS "batched",
                   f.batch_with_order_id AS "batchWith",
                   r.lat AS "pickupLat", r.lng AS "pickupLng", o.dropoff_lat AS "dropoffLat", o.dropoff_lng AS "dropoffLng"
              FROM offers f
              JOIN orders o ON o.id = f.order_id
              JOIN restaurants r ON r.id = o.restaurant_id
             WHERE f.rider_id = :riderId AND f.status = 'PENDING' AND f.expires_at > statement_timestamp()
             ORDER BY f.created_at, f.id
            """, nativeQuery = true)
    List<LiveOffer> findLiveForRider(UUID riderId);

    /** An offer's current state, read fresh after a conditional UPDATE hit 0 rows. */
    interface OfferState {
        String getStatus();

        long getExpiresAtMs();

        /** How long after {@code expires_at} this statement runs (DB clock); negative while still live. */
        long getLateByMs();
    }

    @Query(value = """
            SELECT status AS "status",
                   CAST(FLOOR(EXTRACT(EPOCH FROM expires_at) * 1000) AS bigint) AS "expiresAtMs",
                   CAST(FLOOR(EXTRACT(EPOCH FROM (statement_timestamp() - expires_at)) * 1000) AS bigint) AS "lateByMs"
              FROM offers WHERE id = :offerId
            """, nativeQuery = true)
    Optional<OfferState> findState(UUID offerId);

    /** What the accept endpoint returns: the offer, its order and the assignment (fresh read). */
    interface Assignment {
        UUID getOfferId();

        UUID getOrderId();

        UUID getRiderId();

        String getOfferStatus();

        String getOrderStatus();

        Long getAssignedAtMs();

        Long getRespondedAtMs();

        Integer getDistanceM();

        boolean getBatched();

        UUID getBatchWith();

        double getPickupLat();

        double getPickupLng();

        double getDropoffLat();

        double getDropoffLng();
    }

    @Query(value = """
            SELECT f.id AS "offerId", f.order_id AS "orderId", f.rider_id AS "riderId", f.status AS "offerStatus",
                   o.status AS "orderStatus",
                   CAST(FLOOR(EXTRACT(EPOCH FROM o.assigned_at) * 1000) AS bigint) AS "assignedAtMs",
                   CAST(FLOOR(EXTRACT(EPOCH FROM f.responded_at) * 1000) AS bigint) AS "respondedAtMs",
                   f.distance_m AS "distanceM", f.batched AS "batched",
                   f.batch_with_order_id AS "batchWith",
                   r.lat AS "pickupLat", r.lng AS "pickupLng", o.dropoff_lat AS "dropoffLat", o.dropoff_lng AS "dropoffLng"
              FROM offers f
              JOIN orders o ON o.id = f.order_id
              JOIN restaurants r ON r.id = o.restaurant_id
             WHERE f.id = :offerId
            """, nativeQuery = true)
    Optional<Assignment> findAssignment(UUID offerId);
}
