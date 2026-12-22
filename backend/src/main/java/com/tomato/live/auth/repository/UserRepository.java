package com.tomato.live.auth.repository;

import com.tomato.live.auth.entity.User;
import java.util.Optional;
import java.util.UUID;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;

public interface UserRepository extends JpaRepository<User, UUID> {

    /** A user who can log in (has a password), by case-insensitive email (index users_email_uq). */
    @Query("SELECT u FROM User u WHERE lower(u.email) = lower(:email) AND u.passwordHash IS NOT NULL")
    Optional<User> findLoginUser(String email);
}
