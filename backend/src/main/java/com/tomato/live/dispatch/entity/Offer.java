package com.tomato.live.dispatch.entity;

import org.hibernate.annotations.Immutable;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import java.time.Instant;
import java.util.UUID;

/**
 * Table {@code offers}. {@code status} is contended (accept vs expiry sweeper): change it only with
 * native conditional UPDATEs (CLAUDE.md §4, CONTEXT.md §5). {@code expires_at} comes from the DB clock.
 */
@Entity
@Immutable // insert-only: every later write is a native conditional UPDATE (see CLAUDE.md §4)
@Table(name = "offers")
public class Offer {

    @Id
    @GeneratedValue(strategy = GenerationType.UUID)
    private UUID id;

    private UUID orderId;

    private UUID riderId;

    @Enumerated(EnumType.STRING)
    private OfferStatus status;

    @Column(name = "distance_m")
    private Integer distanceM;

    private boolean batched;

    /** The carried order this one was batched with; null unless {@code batched}. */
    private UUID batchWithOrderId;

    @Column(insertable = false, updatable = false)
    private Instant createdAt;

    private Instant expiresAt;

    private Instant respondedAt;

    protected Offer() {
    }

    public UUID getId() {
        return id;
    }

    public UUID getOrderId() {
        return orderId;
    }

    public UUID getRiderId() {
        return riderId;
    }

    public OfferStatus getStatus() {
        return status;
    }

    public Integer getDistanceM() {
        return distanceM;
    }

    public boolean isBatched() {
        return batched;
    }

    public UUID getBatchWithOrderId() {
        return batchWithOrderId;
    }

    public Instant getCreatedAt() {
        return createdAt;
    }

    public Instant getExpiresAt() {
        return expiresAt;
    }

    public Instant getRespondedAt() {
        return respondedAt;
    }
}
