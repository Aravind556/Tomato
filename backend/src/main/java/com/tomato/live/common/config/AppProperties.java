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
        @DefaultValue Riders riders,
        @DefaultValue RedisBreaker redisBreaker,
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
        if (riders == null) {
            riders = Riders.DEFAULTS;
        }
        if (redisBreaker == null) {
            redisBreaker = RedisBreaker.DEFAULTS;
        }
        if (dispatch != null && dispatch.riderOffline() != null
                && riders.riderHashTtl().compareTo(dispatch.riderOffline()) <= 0) {
            throw new IllegalArgumentException(
                    "app.riders.rider-hash-ttl must be longer than app.dispatch.rider-offline (RIDER_OFFLINE_SECONDS)");
        }
        if (dispatch != null && dispatch.riderOffline() != null
                && riders.neverPingedOfflineAfter().compareTo(dispatch.riderOffline()) < 0) {
            throw new IllegalArgumentException("app.riders.never-pinged-offline-after "
                    + "(RIDER_NEVER_PINGED_OFFLINE_SECONDS) must be >= app.dispatch.rider-offline (RIDER_OFFLINE_SECONDS)");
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
     * Rider location pings and presence (step 4, CONTEXT.md D17/D18). The offline window itself is
     * {@code app.dispatch.rider-offline}.
     *
     * @param pingMaxSpeedMps         a ping whose {@code speed} (m/s) is above this is a 400 (sane-value cap)
     * @param maxClockSkew            a ping {@code ts} further than this in the future (Redis clock) is replaced by
     *                                the server time, so one bad client clock cannot freeze a rider's position
     * @param speedEwmaAlpha          weight of the newest speed sample in the EWMA, in (0, 1]
     * @param etaSpeedMinKmh          lower clamp of every speed sample (PRD §3.6: 10 km/h)
     * @param etaSpeedMaxKmh          upper clamp of every speed sample (PRD §3.6: 35 km/h)
     * @param etaSpeedDefaultKmh      EWMA value before any sample exists (PRD §3.6: 20 km/h)
     * @param batchSize               ids per SPOP / per batched UPDATE / per sweep round (flusher, sweeper, reconcile);
     *                                at most {@value #MAX_BATCH_SIZE} (Lua {@code unpack} limits, see sweep.lua)
     * @param cameOnlineFlushInterval delay between came-online flushes (D17)
     * @param sweepInterval           delay between offline sweeps
     * @param reconcileInterval       delay between Redis/Postgres presence reconciliations
     * @param maxRoundsPerTick        upper bound of SPOP / sweep rounds in one flush / sweep tick, so one tick
     *                                cannot run for long (max ids per tick = rounds × batch-size)
     * @param evalSeedChunk           eval riders per {@code seed_riders.lua} call (each rider is one KEYS entry)
     * @param workerShutdownTimeout   on shutdown, how long to wait for in-flight presence ticks to finish
     * @param riderHashTtl            TTL of {@code rider:{id}}, refreshed by every ping: the hash of a rider that
     *                                stopped pinging (or a deleted rider whose token still works) expires.
     *                                Must be longer than the offline window
     * @param neverPingedOfflineAfter how long an eval-seeded rider that has NEVER pinged stays online (D19), instead
     *                                of the offline window. Its first ping puts it on the normal offline window.
     *                                Must be >= the offline window and at most {@code MAX_NEVER_PINGED_OFFLINE_AFTER}
     *                                (1 h). The seeded {@code rider:{id}} hash lives this long + offline window
     *                                + sweep interval + 1 min
     */
    public record Riders(@DefaultValue("70") double pingMaxSpeedMps,
                         @DefaultValue("60s") Duration maxClockSkew,
                         @DefaultValue("0.3") double speedEwmaAlpha,
                         @DefaultValue("10") double etaSpeedMinKmh,
                         @DefaultValue("35") double etaSpeedMaxKmh,
                         @DefaultValue("20") double etaSpeedDefaultKmh,
                         @DefaultValue("500") int batchSize,
                         @DefaultValue("1s") Duration cameOnlineFlushInterval,
                         @DefaultValue("5s") Duration sweepInterval,
                         @DefaultValue("60s") Duration reconcileInterval,
                         @DefaultValue("20") int maxRoundsPerTick,
                         @DefaultValue("500") int evalSeedChunk,
                         @DefaultValue("5s") Duration workerShutdownTimeout,
                         @DefaultValue("10m") Duration riderHashTtl,
                         @DefaultValue("10m") Duration neverPingedOfflineAfter) {

        /** Cap of {@code batch-size} and {@code eval-seed-chunk}; Redis' Lua {@code unpack()} fails near 8000. */
        public static final int MAX_BATCH_SIZE = 5_000;
        public static final int MAX_ROUNDS_PER_TICK = 1_000;
        /** Upper bound of {@code never-pinged-offline-after}: a never-pinged rider is a safety net, not a fleet. */
        public static final Duration MAX_NEVER_PINGED_OFFLINE_AFTER = Duration.ofHours(1);

        public static final Riders DEFAULTS = new Riders(70, Duration.ofSeconds(60), 0.3, 10, 35, 20, 500,
                Duration.ofSeconds(1), Duration.ofSeconds(5), Duration.ofSeconds(60), 20, 500, Duration.ofSeconds(5),
                Duration.ofMinutes(10), Duration.ofMinutes(10));

        public Riders {
            if (!(pingMaxSpeedMps > 0) || Double.isInfinite(pingMaxSpeedMps)) {
                throw new IllegalArgumentException("app.riders.ping-max-speed-mps must be a positive number");
            }
            requirePositive(maxClockSkew, "app.riders.max-clock-skew");
            if (!(speedEwmaAlpha > 0 && speedEwmaAlpha <= 1)) {
                throw new IllegalArgumentException("app.riders.speed-ewma-alpha must be in (0, 1]");
            }
            if (!(etaSpeedMinKmh > 0 && etaSpeedMinKmh <= etaSpeedDefaultKmh && etaSpeedDefaultKmh <= etaSpeedMaxKmh)
                    || Double.isInfinite(etaSpeedMaxKmh)) {
                throw new IllegalArgumentException("app.riders.eta-speed-*-kmh must satisfy 0 < min <= default <= max");
            }
            if (batchSize < 1 || batchSize > MAX_BATCH_SIZE) {
                throw new IllegalArgumentException("app.riders.batch-size must be in 1.." + MAX_BATCH_SIZE);
            }
            requirePositive(cameOnlineFlushInterval, "app.riders.came-online-flush-interval");
            requirePositive(sweepInterval, "app.riders.sweep-interval");
            requirePositive(reconcileInterval, "app.riders.reconcile-interval");
            if (maxRoundsPerTick < 1 || maxRoundsPerTick > MAX_ROUNDS_PER_TICK) {
                throw new IllegalArgumentException("app.riders.max-rounds-per-tick must be in 1.." + MAX_ROUNDS_PER_TICK);
            }
            if (evalSeedChunk < 1 || evalSeedChunk > MAX_BATCH_SIZE) {
                throw new IllegalArgumentException("app.riders.eval-seed-chunk must be in 1.." + MAX_BATCH_SIZE);
            }
            requirePositive(workerShutdownTimeout, "app.riders.worker-shutdown-timeout");
            requirePositive(riderHashTtl, "app.riders.rider-hash-ttl");
            requirePositive(neverPingedOfflineAfter, "app.riders.never-pinged-offline-after");
            if (neverPingedOfflineAfter.compareTo(MAX_NEVER_PINGED_OFFLINE_AFTER) > 0) {
                throw new IllegalArgumentException("app.riders.never-pinged-offline-after "
                        + "(RIDER_NEVER_PINGED_OFFLINE_SECONDS) must be at most " + MAX_NEVER_PINGED_OFFLINE_AFTER);
            }
        }

        private static void requirePositive(Duration value, String name) {
            if (value == null || value.isNegative() || value.isZero()) {
                throw new IllegalArgumentException(name + " must be a positive duration");
            }
        }
    }

    /**
     * Circuit breaker in front of Redis on the ping path and the presence workers (CONTEXT.md D18).
     *
     * @param failureThreshold consecutive Redis failures or timeouts that open the breaker
     * @param openFor          cool-down while OPEN; then one probe call is let through (HALF_OPEN)
     * @param retryAfterMin    lower bound of the random {@code Retry-After} sent with a shed 503 (whole seconds)
     * @param retryAfterMax    upper bound of that random value (whole seconds)
     */
    public record RedisBreaker(@DefaultValue("5") int failureThreshold,
                               @DefaultValue("5s") Duration openFor,
                               @DefaultValue("1s") Duration retryAfterMin,
                               @DefaultValue("5s") Duration retryAfterMax) {

        public static final RedisBreaker DEFAULTS =
                new RedisBreaker(5, Duration.ofSeconds(5), Duration.ofSeconds(1), Duration.ofSeconds(5));

        public RedisBreaker {
            if (failureThreshold < 1) {
                throw new IllegalArgumentException("app.redis-breaker.failure-threshold must be at least 1");
            }
            if (openFor == null || openFor.isNegative() || openFor.isZero()) {
                throw new IllegalArgumentException("app.redis-breaker.open-for must be a positive duration");
            }
            if (retryAfterMin == null || retryAfterMin.toSeconds() < 1 || retryAfterMin.toMillis() % 1000 != 0) {
                throw new IllegalArgumentException("app.redis-breaker.retry-after-min must be whole seconds, >= 1s");
            }
            if (retryAfterMax == null || retryAfterMax.toMillis() % 1000 != 0
                    || retryAfterMax.compareTo(retryAfterMin) < 0) {
                throw new IllegalArgumentException(
                        "app.redis-breaker.retry-after-max must be whole seconds, >= retry-after-min");
            }
        }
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
