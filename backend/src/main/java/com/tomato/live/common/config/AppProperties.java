package com.tomato.live.common.config;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Locale;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

/**
 * Every {@code app.*} setting (CONTEXT.md §8), bound from application*.yml and env vars.
 * Invalid values fail startup with a message naming the env var. Secrets are masked in toString.
 *
 * @param requireRealSecrets set to true by the prod profile: placeholder secrets ("change-me…") are rejected
 */
@ConfigurationProperties("app")
public record AppProperties(
        Jwt jwt,
        Webhook webhook,
        @DefaultValue Eval eval,
        @DefaultValue Db db,
        Admin admin,
        @DefaultValue Dispatch dispatch,
        @DefaultValue Workers workers,
        boolean requireRealSecrets) {

    private static final String PLACEHOLDER_MARKER = "change-me";

    public AppProperties {
        if (jwt == null) {
            throw new IllegalArgumentException("app.jwt.secret (JWT_SECRET) must be set");
        }
        if (webhook == null) {
            throw new IllegalArgumentException("app.webhook.secret (PAYMENT_WEBHOOK_SECRET) must be set");
        }
        if (admin == null) {
            throw new IllegalArgumentException("app.admin.password (ADMIN_PASSWORD) must be set");
        }
        if (requireRealSecrets) {
            rejectPlaceholder(jwt.secret(), "app.jwt.secret (JWT_SECRET)");
            rejectPlaceholder(admin.password(), "app.admin.password (ADMIN_PASSWORD)");
        }
    }

    private static void rejectPlaceholder(String value, String name) {
        if (value.toLowerCase(Locale.ROOT).contains(PLACEHOLDER_MARKER)) {
            throw new IllegalArgumentException(name + " still has a placeholder value; set a real secret");
        }
    }

    /** HS256 signing secret ({@code JWT_SECRET}, at least 32 bytes) and token lifetime ({@code JWT_TTL_HOURS}). */
    public record Jwt(String secret, Duration ttl) {

        public static final int MIN_SECRET_BYTES = 32;

        public Jwt {
            if (secret == null || secret.getBytes(StandardCharsets.UTF_8).length < MIN_SECRET_BYTES) {
                throw new IllegalArgumentException(
                        "app.jwt.secret (JWT_SECRET) must be set and at least " + MIN_SECRET_BYTES + " bytes long");
            }
            if (ttl == null) {
                ttl = Duration.ofHours(24);
            }
            if (ttl.isNegative() || ttl.isZero()) {
                throw new IllegalArgumentException("app.jwt.ttl (JWT_TTL_HOURS) must be positive");
            }
        }

        @Override
        public String toString() {
            return "Jwt[secret=***, ttl=" + ttl + "]";
        }
    }

    /**
     * Payment webhook HMAC secret ({@code PAYMENT_WEBHOOK_SECRET}), timestamp tolerance and the maximum request
     * body ({@code WEBHOOK_MAX_BODY_BYTES}, default 65536; larger bodies are refused before they are buffered).
     */
    public record Webhook(String secret, Duration tolerance, @DefaultValue("65536") int maxBodyBytes) {

        public Webhook {
            if (secret == null || secret.isBlank()) {
                throw new IllegalArgumentException("app.webhook.secret (PAYMENT_WEBHOOK_SECRET) must be set");
            }
            if (tolerance == null) {
                tolerance = Duration.ofSeconds(300);
            }
            if (maxBodyBytes <= 0) {
                throw new IllegalArgumentException("app.webhook.max-body-bytes (WEBHOOK_MAX_BODY_BYTES) must be > 0");
            }
        }

        @Override
        public String toString() {
            return "Webhook[secret=***, tolerance=" + tolerance + ", maxBodyBytes=" + maxBodyBytes + "]";
        }
    }

    /** {@code EVAL_HOOKS_ENABLED}: exposes {@code POST /api/eval/actors}. */
    public record Eval(@DefaultValue("false") boolean enabled) {
    }

    /**
     * {@code DB_RESET_ON_START}, the database name the reset is allowed to wipe (DbResetRunner refuses any
     * other database) and the retry budget of critical writes on pool exhaustion ({@code DbRetry}, D14).
     */
    public record Db(@DefaultValue("true") boolean resetOnStart, @DefaultValue("tomato") String expectedName,
                     @DefaultValue CriticalRetry criticalRetry) {

        public Db {
            if (criticalRetry == null) {
                criticalRetry = CriticalRetry.DEFAULTS;
            }
        }
    }

    /**
     * Retry of critical writes (order create, status change; step 5: offer accept) when no pooled connection
     * could be acquired. Each attempt waits up to Hikari's {@code connection-timeout}, then sleeps a jittered
     * backoff that starts at {@code initialBackoff}, doubles, and is capped at {@code maxBackoff}. Jitter only
     * shortens a sleep. Defaults, worst case: 5 × 5 s wait + 200 + 400 + 800 + 1600 ms ≈ 28 s (< 30 s).
     */
    public record CriticalRetry(@DefaultValue("5") int maxAttempts, @DefaultValue("200ms") Duration initialBackoff,
                                @DefaultValue("2s") Duration maxBackoff) {

        public static final CriticalRetry DEFAULTS =
                new CriticalRetry(5, Duration.ofMillis(200), Duration.ofSeconds(2));

        public CriticalRetry {
            if (maxAttempts < 1) {
                throw new IllegalArgumentException(
                        "app.db.critical-retry.max-attempts (DB_CRITICAL_RETRY_MAX_ATTEMPTS) must be at least 1");
            }
            if (initialBackoff == null || initialBackoff.isNegative()) {
                throw new IllegalArgumentException(
                        "app.db.critical-retry.initial-backoff (DB_CRITICAL_RETRY_INITIAL_BACKOFF) must be >= 0");
            }
            if (maxBackoff == null || maxBackoff.compareTo(initialBackoff) < 0) {
                throw new IllegalArgumentException(
                        "app.db.critical-retry.max-backoff (DB_CRITICAL_RETRY_MAX_BACKOFF) must be >= initial-backoff");
            }
        }
    }

    /** Seeded admin account ({@code ADMIN_EMAIL}, {@code ADMIN_PASSWORD}). */
    public record Admin(String email, String password) {

        public Admin {
            if (email == null || email.isBlank()) {
                throw new IllegalArgumentException("app.admin.email (ADMIN_EMAIL) must be set");
            }
            if (password == null || password.isBlank()) {
                throw new IllegalArgumentException("app.admin.password (ADMIN_PASSWORD) must be set");
            }
            email = email.trim().toLowerCase(Locale.ROOT);
        }

        @Override
        public String toString() {
            return "Admin[email=" + email + ", password=***]";
        }
    }

    /** Offer time-to-live ({@code OFFER_TTL_SECONDS}) and rider silence before offline ({@code RIDER_OFFLINE_SECONDS}). */
    public record Dispatch(@DefaultValue("30s") Duration offerTtl, @DefaultValue("60s") Duration riderOffline) {
    }

    /**
     * Background workers (dispatch consumers, expiry sweeper, offline detector). Every future
     * {@code @Scheduled} / stream-consumer bean must be
     * {@code @ConditionalOnBooleanProperty(name = "app.workers.enabled", matchIfMissing = true)} so a
     * second app context (e.g. StartupResetIT) can boot without starting them.
     */
    public record Workers(@DefaultValue("true") boolean enabled) {
    }
}
