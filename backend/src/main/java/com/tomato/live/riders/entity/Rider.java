package com.tomato.live.riders.entity;

import org.hibernate.annotations.Immutable;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.PostLoad;
import jakarta.persistence.PostPersist;
import jakarta.persistence.Table;
import jakarta.persistence.Transient;
import java.time.Instant;
import java.util.UUID;
import org.springframework.data.domain.Persistable;

/**
 * Table {@code riders}. Identity rule: {@code id = user_id = users.id = JWT sub}.
 * Counters ({@code active_load}, {@code pending_offers}) and presence are contended: change them only
 * with native conditional UPDATEs, never load → set → save (CLAUDE.md §4).
 */
@Entity
@Immutable // insert-only: every later write is a native conditional UPDATE (see CLAUDE.md §4)
@Table(name = "riders")
public class Rider implements Persistable<UUID> {

    @Id
    private UUID id;

    private UUID userId;

    private int capacity;

    private int activeLoad;

    private int pendingOffers;

    private boolean online;

    private Instant lastSeenAt;

    @Column(insertable = false, updatable = false)
    private Instant createdAt;

    @Transient
    private boolean newEntity = true;

    protected Rider() {
    }

    /** A new rider row for an existing rider user; the rider id is the user id. */
    public Rider(UUID userId, int capacity, boolean online, Instant lastSeenAt) {
        this.id = userId;
        this.userId = userId;
        this.capacity = capacity;
        this.online = online;
        this.lastSeenAt = lastSeenAt;
    }

    @Override
    public UUID getId() {
        return id;
    }

    public UUID getUserId() {
        return userId;
    }

    public int getCapacity() {
        return capacity;
    }

    public int getActiveLoad() {
        return activeLoad;
    }

    public int getPendingOffers() {
        return pendingOffers;
    }

    public boolean isOnline() {
        return online;
    }

    public Instant getLastSeenAt() {
        return lastSeenAt;
    }

    public Instant getCreatedAt() {
        return createdAt;
    }

    @Override
    public boolean isNew() {
        return newEntity;
    }

    @PostPersist
    @PostLoad
    void markNotNew() {
        newEntity = false;
    }
}
