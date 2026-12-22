package com.tomato.live.restaurants.entity;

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

/** Table {@code restaurants}. Identity rule: {@code id = user_id = users.id = JWT sub}. */
@Entity
@Table(name = "restaurants")
public class Restaurant implements Persistable<UUID> {

    @Id
    private UUID id;

    private UUID userId;

    private String name;

    private double lat;

    private double lng;

    private int prepMinutes;

    @Column(insertable = false, updatable = false)
    private Instant createdAt;

    @Transient
    private boolean newEntity = true;

    protected Restaurant() {
    }

    /** A new restaurant row for an existing restaurant user; the restaurant id is the user id. */
    public Restaurant(UUID userId, String name, double lat, double lng, int prepMinutes) {
        this.id = userId;
        this.userId = userId;
        this.name = name;
        this.lat = lat;
        this.lng = lng;
        this.prepMinutes = prepMinutes;
    }

    @Override
    public UUID getId() {
        return id;
    }

    public UUID getUserId() {
        return userId;
    }

    public String getName() {
        return name;
    }

    public double getLat() {
        return lat;
    }

    public double getLng() {
        return lng;
    }

    public int getPrepMinutes() {
        return prepMinutes;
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
