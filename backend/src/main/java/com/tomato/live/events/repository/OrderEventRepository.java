package com.tomato.live.events.repository;

import com.tomato.live.events.entity.OrderEvent;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;

/**
 * {@code order_events}: written only through {@code OrderEventLog} (native insert, so the DB fills
 * {@code seq} and {@code at} and a later read in the same transaction sees them), read as the timeline.
 */
public interface OrderEventRepository extends JpaRepository<OrderEvent, UUID> {

    /**
     * Appends one event. {@code fromStatus}, {@code toStatus}, {@code actorId} and {@code actorRole} may be
     * null (Spring Data JPA binds them as typed nulls).
     */
    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Query(value = """
            INSERT INTO order_events (order_id, type, from_status, to_status, actor_id, actor_role, payload)
            VALUES (:orderId, :type, :fromStatus, :toStatus, :actorId, :actorRole, CAST(:payload AS jsonb))
            """, nativeQuery = true)
    int append(UUID orderId, String type, String fromStatus, String toStatus, UUID actorId, String actorRole,
               String payload);

    /** The newest event of an order: its type, its payload {@code reason} (may be null) and whether it is recent. */
    interface LatestEvent {
        String getType();

        String getReason();

        boolean getRecent();
    }

    /**
     * The order's newest event; {@code recent} = written less than {@code withinMs} ago (DB clock). Used to throttle
     * repeated {@code DISPATCH_RETRY_SCHEDULED} rows. Index {@code order_events_order_idx (order_id, at, seq)}.
     */
    @Query(value = """
            SELECT type AS "type", payload ->> 'reason' AS "reason",
                   at > statement_timestamp() - CAST(:withinMs AS bigint) * interval '1 millisecond' AS "recent"
              FROM order_events WHERE order_id = :orderId
             ORDER BY at DESC, seq DESC LIMIT 1
            """, nativeQuery = true)
    Optional<LatestEvent> findLatest(UUID orderId, long withinMs);

    /** The order's timeline in write order ({@code seq} is an identity, so it is total and stable). */
    List<OrderEvent> findByOrderIdOrderBySeqAsc(UUID orderId);
}
