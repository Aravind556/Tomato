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

    /** Payment webhook HMAC secret ({@code PAYMENT_WEBHOOK_SECRET}) and timestamp tolerance. */
    public record Webhook(String secret, Duration tolerance) {

        public Webhook {
            if (secret == null || secret.isBlank()) {
                throw new IllegalArgumentException("app.webhook.secret (PAYMENT_WEBHOOK_SECRET) must be set");
            }
            if (tolerance == null) {
                tolerance = Duration.ofSeconds(300);
            }
        }

        @Override
        public String toString() {
            return "Webhook[secret=***, tolerance=" + tolerance + "]";
        }
    }

    /** {@code EVAL_HOOKS_ENABLED}: exposes {@code POST /api/eval/actors}. */
    public record Eval(@DefaultValue("false") boolean enabled) {
    }

    /**
     * {@code DB_RESET_ON_START} and the database name the reset is allowed to wipe
     * (DbResetRunner refuses any other database).
     */
    public record Db(@DefaultValue("true") boolean resetOnStart, @DefaultValue("tomato") String expectedName) {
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
