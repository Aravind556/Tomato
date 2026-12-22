package com.tomato.live.events.entity;

import com.tomato.live.common.security.Role;
import com.tomato.live.orders.entity.OrderStatus;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import java.time.Instant;
import java.util.Map;
import java.util.UUID;
import org.hibernate.annotations.Immutable;
import org.hibernate.annotations.JdbcTypeCode;
import org.hibernate.type.SqlTypes;

/**
 * Table {@code order_events}: the append-only order log read by AI support. Rows are inserted only by
 * {@code OrderEventLog} through the native {@code OrderEventRepository.append} and never updated; this
 * entity is read-only (the timeline). {@code seq} (identity) and {@code at} ({@code clock_timestamp()})
 * are set by the database.
 */
@Entity
@Immutable // append-only: inserted natively via OrderEventLog, never updated
@Table(name = "order_events")
public class OrderEvent {

    @Id
    @GeneratedValue(strategy = GenerationType.UUID)
    private UUID id;

    @Column(insertable = false, updatable = false)
    private Long seq;

    private UUID orderId;

    @Enumerated(EnumType.STRING)
    private OrderEventType type;

    @Enumerated(EnumType.STRING)
    private OrderStatus fromStatus;

    @Enumerated(EnumType.STRING)
    private OrderStatus toStatus;

    private UUID actorId;

    @Enumerated(EnumType.STRING)
    private Role actorRole;

    @JdbcTypeCode(SqlTypes.JSON)
    private Map<String, Object> payload;

    @Column(insertable = false, updatable = false)
    private Instant at;

    protected OrderEvent() {
    }

    public UUID getId() {
        return id;
    }

    public Long getSeq() {
        return seq;
    }

    public UUID getOrderId() {
        return orderId;
    }

    public OrderEventType getType() {
        return type;
    }

    public OrderStatus getFromStatus() {
        return fromStatus;
    }

    public OrderStatus getToStatus() {
        return toStatus;
    }

    public UUID getActorId() {
        return actorId;
    }

    public Role getActorRole() {
        return actorRole;
    }

    public Map<String, Object> getPayload() {
        return payload;
    }

    public Instant getAt() {
        return at;
    }
}
