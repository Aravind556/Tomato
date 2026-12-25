package com.tomato.live.orders.entity;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.hibernate.annotations.Immutable;
import org.hibernate.annotations.JdbcTypeCode;
import org.hibernate.type.SqlTypes;

/**
 * Table {@code orders}. Foreign keys are plain UUIDs (no associations, no lazy loading).
 * {@code status}, {@code payment_status}, {@code rider_id} and {@code dispatch_attempt} are contended:
 * change them only with native conditional UPDATEs on the repository (CLAUDE.md §4), never load → set → save.
 * Rows are created only by {@code OrderRepository.insertIfAbsent} (native {@code INSERT … ON CONFLICT DO NOTHING}),
 * never by {@code save}, so there is no public constructor.
 */
@Entity
@Immutable // insert-only: every later write is a native conditional UPDATE (see CLAUDE.md §4)
@Table(name = "orders")
public class Order {

    @Id
    @GeneratedValue(strategy = GenerationType.UUID)
    private UUID id;

    private UUID customerId;

    private UUID restaurantId;

    private UUID riderId;

    @Enumerated(EnumType.STRING)
    private OrderStatus status;

    @Enumerated(EnumType.STRING)
    private PaymentStatus paymentStatus;

    @JdbcTypeCode(SqlTypes.JSON)
    private List<Map<String, Object>> items;

    @Column(precision = 10, scale = 2)
    private BigDecimal subtotal;

    @Column(precision = 10, scale = 2)
    private BigDecimal deliveryFee;

    @Column(precision = 4, scale = 2)
    private BigDecimal surgeMultiplier;

    @Column(precision = 10, scale = 2)
    private BigDecimal total;

    private double dropoffLat;

    private double dropoffLng;

    private String dropoffAddress;

    private String idempotencyKey;

    private String requestHash;

    private int dispatchAttempt;

    private String cancelReason;

    private Instant promisedAt;

    /** When the order became READY (DB clock, set by the transition); null before. Dispatch's "READY since". */
    private Instant readyAt;

    private Instant assignedAt;

    /** When the unfinished order was found past {@code promised_at} (one ETA_BREACHED event); null otherwise. */
    private Instant etaBreachedAt;

    /** The order its rider already carried when this one joined the trip (step 7 batching); null otherwise. */
    private UUID batchWithOrderId;

    @Column(insertable = false, updatable = false)
    private Instant createdAt;

    @Column(insertable = false, updatable = false)
    private Instant updatedAt;

    protected Order() {
    }

    public UUID getId() {
        return id;
    }

    public UUID getCustomerId() {
        return customerId;
    }

    public UUID getRestaurantId() {
        return restaurantId;
    }

    public UUID getRiderId() {
        return riderId;
    }

    public OrderStatus getStatus() {
        return status;
    }

    public PaymentStatus getPaymentStatus() {
        return paymentStatus;
    }

    public List<Map<String, Object>> getItems() {
        return items;
    }

    public BigDecimal getSubtotal() {
        return subtotal;
    }

    public BigDecimal getDeliveryFee() {
        return deliveryFee;
    }

    public BigDecimal getSurgeMultiplier() {
        return surgeMultiplier;
    }

    public BigDecimal getTotal() {
        return total;
    }

    public double getDropoffLat() {
        return dropoffLat;
    }

    public double getDropoffLng() {
        return dropoffLng;
    }

    public String getDropoffAddress() {
        return dropoffAddress;
    }

    public String getIdempotencyKey() {
        return idempotencyKey;
    }

    public String getRequestHash() {
        return requestHash;
    }

    public int getDispatchAttempt() {
        return dispatchAttempt;
    }

    public String getCancelReason() {
        return cancelReason;
    }

    public Instant getPromisedAt() {
        return promisedAt;
    }

    public Instant getReadyAt() {
        return readyAt;
    }

    public Instant getAssignedAt() {
        return assignedAt;
    }

    public UUID getBatchWithOrderId() {
        return batchWithOrderId;
    }

    public Instant getCreatedAt() {
        return createdAt;
    }

    public Instant getUpdatedAt() {
        return updatedAt;
    }
}
