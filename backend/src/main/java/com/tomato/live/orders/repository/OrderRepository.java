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
     * {@code cancel_reason} is set only when moving to CANCELLED ({@code reason} may be null). Returns the
     * affected row count (0 or 1).
     */
    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Query(value = """
            UPDATE orders
               SET status = :toStatus,
                   cancel_reason = CASE WHEN :toStatus = 'CANCELLED' THEN :reason ELSE cancel_reason END,
                   updated_at = statement_timestamp()
             WHERE id = :orderId
               AND status = :fromStatus
               AND (NOT :requirePaid OR payment_status = 'PAID')
               AND (NOT :requireRider OR rider_id IS NOT NULL)
               AND (NOT :requireRiderMatch OR rider_id = :callerId)
            """, nativeQuery = true)
    int transition(UUID orderId, String fromStatus, String toStatus, String reason, boolean requirePaid,
                   boolean requireRider, boolean requireRiderMatch, UUID callerId);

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
