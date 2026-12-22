package com.tomato.live.auth.entity;

import com.tomato.live.common.security.Role;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.Id;
import jakarta.persistence.PostLoad;
import jakarta.persistence.PostPersist;
import jakarta.persistence.Table;
import jakarta.persistence.Transient;
import java.time.Instant;
import java.util.UUID;
import org.springframework.data.domain.Persistable;

/**
 * Table {@code users}. The id is assigned by the app (it becomes the rider / restaurant id and the
 * JWT sub), so {@link Persistable} tells Spring Data the row is new and {@code save} does a plain
 * insert instead of a select + merge.
 */
@Entity
@Table(name = "users")
public class User implements Persistable<UUID> {

    @Id
    private UUID id;

    @Enumerated(EnumType.STRING)
    private Role role;

    private String name;

    private String email;

    private String passwordHash;

    @Column(insertable = false, updatable = false)
    private Instant createdAt;

    @Transient
    private boolean newEntity = true;

    protected User() {
    }

    /** An actor without login credentials (eval actors). */
    public User(UUID id, Role role, String name) {
        this.id = id;
        this.role = role;
        this.name = name;
    }

    @Override
    public UUID getId() {
        return id;
    }

    public Role getRole() {
        return role;
    }

    public String getName() {
        return name;
    }

    public String getEmail() {
        return email;
    }

    public String getPasswordHash() {
        return passwordHash;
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
