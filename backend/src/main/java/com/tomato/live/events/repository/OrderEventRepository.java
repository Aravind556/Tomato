package com.tomato.live.events.repository;

import com.tomato.live.events.entity.OrderEvent;
import java.util.List;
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

    /** The order's timeline in write order ({@code seq} is an identity, so it is total and stable). */
    List<OrderEvent> findByOrderIdOrderBySeqAsc(UUID orderId);
}
