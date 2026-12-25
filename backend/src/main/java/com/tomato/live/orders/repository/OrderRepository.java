package com.tomato.live.orders.repository;

import com.tomato.live.orders.entity.Order;
import java.math.BigDecimal;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/**
 * {@code orders}. Reads are plain JPA; every write is a native statement whose WHERE clause carries
 * the expected state (CLAUDE.md §4). Nullable parameters are passed as plain Java nulls: Spring Data
 * JPA binds them as typed nulls, so Postgres can infer their type.
 */
public interface OrderRepository extends JpaRepository<Order, UUID> {

    /**
     * Idempotent create. The unique constraint {@code orders_customer_idempotency_uq} makes a concurrent
     * second insert with the same (customer, key) wait for the first transaction, then do nothing.
     * Returns the new id (one element), or an empty list when the key was already used by this customer.
     * {@code dropoffAddress} may be null.
     * {@code promised_at} is computed from the DB clock.
     */
    @Query(value = """
            INSERT INTO orders (customer_id, restaurant_id, status, payment_status, items, subtotal, delivery_fee,
                                surge_multiplier, total, dropoff_lat, dropoff_lng, dropoff_address,
                                idempotency_key, request_hash, dispatch_attempt, promised_at)
            VALUES (:customerId, :restaurantId, 'PLACED', 'PENDING', CAST(:items AS jsonb), :subtotal, :deliveryFee,
                    :surgeMultiplier, :total, :dropoffLat, :dropoffLng, :dropoffAddress,
                    :idempotencyKey, :requestHash, 0,
                    statement_timestamp() + make_interval(secs => :promiseSeconds))
            ON CONFLICT (customer_id, idempotency_key) DO NOTHING
            RETURNING id
            """, nativeQuery = true)
    List<UUID> insertIfAbsent(UUID customerId, UUID restaurantId, String items, BigDecimal subtotal,
                                BigDecimal deliveryFee, BigDecimal surgeMultiplier, BigDecimal total,
                                double dropoffLat, double dropoffLng, String dropoffAddress,
                                String idempotencyKey, String requestHash, double promiseSeconds);

    Optional<Order> findByCustomerIdAndIdempotencyKey(UUID customerId, String idempotencyKey);

    /**
     * One status transition as a single conditional UPDATE. The guards are in the WHERE clause:
     * {@code status = :fromStatus} always; {@code payment_status = 'PAID'} when {@code requirePaid}
     * (PLACED → ACCEPTED); a rider assigned when {@code requireRider}; the rider equal to
     * {@code callerId} when {@code requireRiderMatch} (rider callers; admin bypasses).
     * {@code cancel_reason} is set only when moving to CANCELLED ({@code reason} may be null); {@code ready_at}
     * (dispatch's "READY since", DB clock) only when moving to READY. Returns the affected row count (0 or 1).
     */
    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Query(value = """
            UPDATE orders
               SET status = :toStatus,
                   cancel_reason = CASE WHEN :toStatus = 'CANCELLED' THEN :reason ELSE cancel_reason END,
                   ready_at = CASE WHEN :toStatus = 'READY' THEN statement_timestamp() ELSE ready_at END,
                   updated_at = statement_timestamp()
             WHERE id = :orderId
               AND status = :fromStatus
               AND (NOT :requirePaid OR payment_status = 'PAID')
               AND (NOT :requireRider OR rider_id IS NOT NULL)
               AND (NOT :requireRiderMatch OR rider_id = :callerId)
            """, nativeQuery = true)
    int transition(UUID orderId, String fromStatus, String toStatus, String reason, boolean requirePaid,
                   boolean requireRider, boolean requireRiderMatch, UUID callerId);

    // ------------------------------------------------------------------ dispatch (step 5)

    /** What a dispatch round needs to know about an order before it searches (no lock). */
    interface DispatchContext {
        String getStatus();

        UUID getRiderId();

        double getPickupLat();

        double getPickupLng();

        double getDropoffLat();

        double getDropoffLng();

        /** How long the order has been READY, DB clock ({@code ready_at}, or {@code updated_at} if unknown). */
        long getReadyForMs();

        boolean getHasPendingOffer();
    }

    /**
     * Unlocked read for the start of a dispatch round: status, rider, restaurant position, "READY since" on the DB
     * clock and whether a PENDING offer exists. Everything is re-checked under the order lock before a write.
     */
    @Query(value = """
            SELECT o.status AS "status", o.rider_id AS "riderId", r.lat AS "pickupLat", r.lng AS "pickupLng",
                   o.dropoff_lat AS "dropoffLat", o.dropoff_lng AS "dropoffLng",
                   CAST(EXTRACT(EPOCH FROM (statement_timestamp() - COALESCE(o.ready_at, o.updated_at))) * 1000
                        AS bigint) AS "readyForMs",
                   EXISTS (SELECT 1 FROM offers f WHERE f.order_id = o.id AND f.status = 'PENDING')
                        AS "hasPendingOffer"
              FROM orders o JOIN restaurants r ON r.id = o.restaurant_id
             WHERE o.id = :orderId
            """, nativeQuery = true)
    Optional<DispatchContext> findDispatchContext(UUID orderId);

    /** The contended columns of a locked order row. */
    interface LockedOrder {
        String getStatus();

        UUID getRiderId();
    }

    /**
     * Locks the order row ({@code FOR NO KEY UPDATE}, CONTEXT.md §5 / D9): the first lock of every dispatch write
     * (offer, accept, decline, retry), so the lock order is always order → offer → rider. Re-locking a row this
     * transaction already updated is a no-op that returns the current values.
     */
    @Transactional(propagation = Propagation.MANDATORY)
    @Query(value = """
            SELECT status AS "status", rider_id AS "riderId" FROM orders WHERE id = :orderId FOR NO KEY UPDATE
            """, nativeQuery = true)
    Optional<LockedOrder> lockForDispatch(UUID orderId);

    /**
     * One more dispatch round (offer made or retry scheduled) for a READY, unassigned order; also marks the latest
     * dispatch activity ({@code updated_at}, read by the reconciler). Returns the new attempt number, or nothing when
     * the order is no longer READY and unassigned.
     */
    @Transactional(propagation = Propagation.MANDATORY)
    @Query(value = """
            UPDATE orders SET dispatch_attempt = dispatch_attempt + 1, updated_at = statement_timestamp()
             WHERE id = :orderId AND status = 'READY' AND rider_id IS NULL
            RETURNING dispatch_attempt
            """, nativeQuery = true)
    List<Integer> bumpDispatchAttempt(UUID orderId);

    /**
     * Accept: the order gets its rider. 0 rows = the order is gone (cancelled) or already has a rider. A batched offer
     * also records the carried order, if the rider still holds it now (it may have been delivered since the offer).
     */
    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Query(value = """
            UPDATE orders SET rider_id = :riderId, assigned_at = statement_timestamp(), updated_at = statement_timestamp(),
                   batch_with_order_id = (SELECT h.id FROM offers f JOIN orders h ON h.id = f.batch_with_order_id
                                           WHERE f.id = :offerId AND h.rider_id = :riderId
                                             AND h.status IN ('READY', 'PICKED_UP'))
             WHERE id = :orderId AND rider_id IS NULL AND status = 'READY'
            """, nativeQuery = true)
    int assignRider(UUID orderId, UUID riderId, UUID offerId);

    /**
     * Reconciler (outbox): READY orders without a rider and without a PENDING offer whose last dispatch activity is
     * older than {@code minAgeMs} (DB clock), oldest first. {@code ready_at IS NOT NULL}: only orders that became
     * READY through the state machine (which always enqueues a job) can have lost one. Uses
     * {@code orders_dispatch_backlog_idx}.
     */
    @Query(value = """
            SELECT o.id FROM orders o
             WHERE o.status = 'READY' AND o.rider_id IS NULL AND o.ready_at IS NOT NULL
               AND o.updated_at < statement_timestamp() - CAST(:minAgeMs AS bigint) * interval '1 millisecond'
               AND NOT EXISTS (SELECT 1 FROM offers f WHERE f.order_id = o.id AND f.status = 'PENDING')
             ORDER BY o.updated_at
             LIMIT :limit
            """, nativeQuery = true)
    List<UUID> findDispatchBacklog(long minAgeMs, int limit);

    /** An order a rider holds right now (READY or PICKED_UP with {@code rider_id} set). */
    interface HeldOrder {
        UUID getOrderId();

        UUID getRiderId();
    }

    /**
     * The orders the given riders hold right now: READY / PICKED_UP with {@code rider_id} = one of them. What
     * {@code rider:{id}:orders} must contain (the repair compares the two). Uses {@code orders_rider_idx}.
     */
    @Query(value = """
            SELECT id AS "orderId", rider_id AS "riderId" FROM orders
             WHERE rider_id = ANY(CAST(:riderIds AS uuid[])) AND status IN ('READY', 'PICKED_UP')
            """, nativeQuery = true)
    List<HeldOrder> findHeldByRiders(String riderIds);

    /** An order a rider carries, with its trip (batching). */
    interface CarriedOrder {
        UUID getOrderId();

        UUID getRiderId();

        String getStatus();

        double getPickupLat();

        double getPickupLng();

        double getDropoffLat();

        double getDropoffLng();
    }

    /** The orders the given riders carry (READY / PICKED_UP), each rider's oldest first. Uses {@code orders_rider_idx}. */
    @Query(value = """
            SELECT o.id AS "orderId", o.rider_id AS "riderId", o.status AS "status", r.lat AS "pickupLat",
                   r.lng AS "pickupLng", o.dropoff_lat AS "dropoffLat", o.dropoff_lng AS "dropoffLng"
              FROM orders o JOIN restaurants r ON r.id = o.restaurant_id
             WHERE o.rider_id = ANY(CAST(:riderIds AS uuid[])) AND o.status IN ('READY', 'PICKED_UP')
             ORDER BY o.assigned_at, o.id
            """, nativeQuery = true)
    List<CarriedOrder> findCarriedByRiders(String riderIds);

    /** How many READY orders of one restaurant have neither a rider nor an offer out. */
    interface WaitingOrders {
        double getLat();

        double getLng();

        long getOrders();
    }

    /**
     * Surge demand per restaurant: READY orders that no rider holds or is being offered. An offered order is left out
     * because its offer already takes a slot from the supply side ({@code pending_offers}). Uses
     * {@code orders_dispatch_backlog_idx}.
     */
    @Query(value = """
            SELECT r.lat AS "lat", r.lng AS "lng", count(*) AS "orders"
              FROM orders o JOIN restaurants r ON r.id = o.restaurant_id
             WHERE o.status = 'READY' AND o.rider_id IS NULL
               AND NOT EXISTS (SELECT 1 FROM offers f WHERE f.order_id = o.id AND f.status = 'PENDING')
             GROUP BY r.id
            """, nativeQuery = true)
    List<WaitingOrders> countWaitingByRestaurant();

    /** An order just marked as past its promise. */
    interface BreachedOrder {
        UUID getId();

        UUID getRiderId();

        String getStatus();

        String getPaymentStatus();

        long getPromisedAtMs();
    }

    /**
     * Marks up to {@code limit} unfinished orders whose {@code promised_at} has passed (DB clock), each order once
     * ({@code eta_breached_at IS NULL}). {@code SKIP LOCKED}: an order being changed right now is left for the next
     * check, so this never waits on a request, and several instances may run it at once. Uses
     * {@code orders_eta_watch_idx}.
     */
    @Transactional(propagation = Propagation.MANDATORY)
    @Query(value = """
            UPDATE orders SET eta_breached_at = statement_timestamp(), updated_at = statement_timestamp()
             WHERE id IN (SELECT id FROM orders
                           WHERE eta_breached_at IS NULL AND promised_at <= statement_timestamp()
                             AND status IN ('PLACED', 'ACCEPTED', 'READY', 'PICKED_UP')
                           ORDER BY promised_at LIMIT :limit
                           FOR NO KEY UPDATE SKIP LOCKED)
               AND eta_breached_at IS NULL AND status IN ('PLACED', 'ACCEPTED', 'READY', 'PICKED_UP')
            RETURNING id AS "id", rider_id AS "riderId", status AS "status", payment_status AS "paymentStatus",
                      CAST(FLOOR(EXTRACT(EPOCH FROM promised_at) * 1000) AS bigint) AS "promisedAtMs"
            """, nativeQuery = true)
    List<BreachedOrder> markEtaBreached(int limit);

    /** The payment-relevant columns of an order (aliases are quoted so they map to the getters). */
    interface PaymentView {
        BigDecimal getTotal();

        String getPaymentStatus();

        String getStatus();
    }

    /**
     * Locks the order row ({@code FOR NO KEY UPDATE}, CONTEXT §5) and returns what the payment webhook
     * needs. Deliveries for one order are serialised here, so the checks after it cannot go stale.
     */
    @Query(value = """
            SELECT total AS "total", payment_status AS "paymentStatus", status AS "status"
              FROM orders WHERE id = :orderId FOR NO KEY UPDATE
            """, nativeQuery = true)
    Optional<PaymentView> lockPaymentView(UUID orderId);

    /** PENDING (or an earlier FAILED attempt) → PAID. Returns 1, or 0 when already PAID. */
    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Query(value = """
            UPDATE orders SET payment_status = 'PAID', updated_at = statement_timestamp()
             WHERE id = :orderId AND payment_status IN ('PENDING', 'FAILED')
            """, nativeQuery = true)
    int markPaid(UUID orderId);

    /** PENDING → FAILED (a PAID order is never downgraded). Returns 1, or 0 when not PENDING. */
    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Query(value = """
            UPDATE orders SET payment_status = 'FAILED', updated_at = statement_timestamp()
             WHERE id = :orderId AND payment_status = 'PENDING'
            """, nativeQuery = true)
    int markPaymentFailed(UUID orderId);

    /**
     * Rider presence (D17, {@code RIDER_WENT_OFFLINE}): of {@code ids} (a Postgres array literal,
     * {@code {id,id}}, read from Redis and possibly stale), returns the existing orders and locks them
     * {@code FOR KEY SHARE} in id order, the first lock of the offline transaction (order → rider). KEY SHARE is
     * what the {@code order_events} FK check takes anyway; it conflicts only with {@code FOR UPDATE}, DELETE and
     * key changes, none of which this app does to orders, and NOT with the {@code FOR NO KEY UPDATE} / plain
     * UPDATEs of status changes (D9), so it never waits on them. {@code MANDATORY}: a lock outside a transaction
     * would be released at once.
     */
    @Transactional(propagation = Propagation.MANDATORY)
    @Query(value = """
            SELECT id FROM orders WHERE id = ANY(CAST(:ids AS uuid[])) ORDER BY id FOR KEY SHARE
            """, nativeQuery = true)
    List<UUID> lockExistingForKeyShare(String ids);
}
