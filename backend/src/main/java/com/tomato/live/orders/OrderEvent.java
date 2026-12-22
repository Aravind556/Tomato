package com.tomato.live.orders;

import org.hibernate.annotations.Immutable;
import com.tomato.live.common.security.Role;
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
import org.hibernate.annotations.JdbcTypeCode;
import org.hibernate.type.SqlTypes;

/**
 * Table {@code order_events}: the append-only order log read by AI support. {@code seq} (identity) and
 * {@code at} ({@code clock_timestamp()}) are set by the database, so they are read-only here.
 */
@Entity
@Immutable // insert-only: every later write is a native conditional UPDATE (see CLAUDE.md §4)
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

    public OrderEvent(UUID orderId, OrderEventType type, OrderStatus fromStatus, OrderStatus toStatus,
                      UUID actorId, Role actorRole, Map<String, Object> payload) {
        this.orderId = orderId;
        this.type = type;
        this.fromStatus = fromStatus;
        this.toStatus = toStatus;
        this.actorId = actorId;
        this.actorRole = actorRole;
        this.payload = payload == null ? Map.of() : payload;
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
