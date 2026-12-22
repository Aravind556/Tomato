package com.tomato.live.payments.entity;

import org.hibernate.annotations.Immutable;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.UUID;

/**
 * Table {@code payment_events}: one row per APPLIED provider event id (webhook dedupe). A delivery rejected for an
 * amount mismatch, an unknown order (404) or an unknown event type writes no row here, so its id stays usable
 * (D15). The dedupe insert is race-critical, so it is a native {@code INSERT … ON CONFLICT (event_id) DO NOTHING}
 * with the row count checked; this entity is for reads. {@code order_id} has no FK.
 */
@Entity
@Immutable // insert-only: every later write is a native conditional UPDATE (see CLAUDE.md §4)
@Table(name = "payment_events")
public class PaymentEvent {

    @Id
    private String eventId;

    private UUID orderId;

    private String type;

    @Column(precision = 10, scale = 2)
    private BigDecimal amount;

    private Long signatureTs;

    private String outcome;

    @Column(insertable = false, updatable = false)
    private Instant receivedAt;

    protected PaymentEvent() {
    }

    public String getEventId() {
        return eventId;
    }

    public UUID getOrderId() {
        return orderId;
    }

    public String getType() {
        return type;
    }

    public BigDecimal getAmount() {
        return amount;
    }

    public Long getSignatureTs() {
        return signatureTs;
    }

    public String getOutcome() {
        return outcome;
    }

    public Instant getReceivedAt() {
        return receivedAt;
    }
}
