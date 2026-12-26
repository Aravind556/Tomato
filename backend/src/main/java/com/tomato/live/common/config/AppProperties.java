package com.tomato.live.common.config;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Locale;
import java.util.regex.Pattern;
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
        @DefaultValue Tracking tracking,
        @DefaultValue RateLimit rateLimit,
        @DefaultValue Surge surge,
        @DefaultValue Batching batching,
        @DefaultValue Support support,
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

    /**
     * Dispatch (step 5, PRD §3.5). Offer time-to-live ({@code OFFER_TTL_SECONDS}) and rider silence before offline
     * ({@code RIDER_OFFLINE_SECONDS}), plus the dispatch engine settings.
     *
     * @param workers               stream consumers ({@code dispatch:jobs}, group {@code dispatchers}) per instance,
     *                              each on its own virtual thread ({@code DISPATCH_WORKERS})
     * @param radiiKm               GEOSEARCH radii around the restaurant, tried in order in every dispatch round
     *                              (strictly increasing; the last one is the max radius)
     * @param candidateCount        GEOSEARCH COUNT per radius (over-fetch: ghosts and full riders take slots)
     * @param maxCandidateCount     when a search is saturated with ineligible riders its COUNT grows up to this
     * @param maxOfferAttempts      candidates tried (one short offer transaction each) before a round gives up
     * @param retryDelay            delay of the next round when no offer could be made ({@code dispatch:delayed})
     * @param retryEventInterval    a {@code DISPATCH_RETRY_SCHEDULED} event with the same reason as the order's
     *                              previous event is written at most once per this interval (log stays readable)
     * @param reofferCooldown       a rider who declined / let expire an offer for an order is not offered that order
     *                              again for this long
     * @param unpingedFallbackAfter D19(b): a never-pinged rider is offered an order only once it has been READY this
     *                              long and no pinged rider with capacity is within the max radius
     * @param expirySweepInterval   delay between expiry sweeps of PENDING offers past {@code expires_at}
     * @param expiryBatchSize       offers expired per sweep statement
     * @param delayedPollInterval   delay between moves of due retries from {@code dispatch:delayed} to the stream
     * @param reconcileInterval     delay between reconciler (outbox) runs
     * @param reconcileMinAge       a READY order without rider or PENDING offer is re-enqueued by the reconciler once
     *                              its last dispatch activity ({@code orders.updated_at}) is older than this; must be
     *                              longer than {@code retryDelay}
     * @param reconcileBatchSize    orders re-enqueued per reconciler run at most
     * @param claimMinIdle          stream entries pending this long (consumer died or failed) are claimed
     *                              (XAUTOCLAIM) by a live consumer
     * @param claimInterval         how often each consumer looks for such entries
     * @param readBlock             XREADGROUP BLOCK of a consumer's blocking read; must stay at least
     *                              {@link #MIN_READ_TIMEOUT_MARGIN} below {@code consumerCommandTimeout}
     * @param streamMaxLen          approximate MAXLEN of {@code dispatch:jobs} (handled entries are deleted on ack)
     * @param workerShutdownTimeout on shutdown, how long to wait for the dispatch workers to finish
     * @param consumerCommandTimeout command timeout of the stream consumers' OWN Lettuce connection factory (only
     *                              their blocking XREADGROUP uses it; everything else keeps the shared
     *                              {@code spring.data.redis.timeout} and the circuit breaker). A read whose reply
     *                              arrives after this timeout would leave the delivered entry in the consumer's
     *                              PEL until XAUTOCLAIM, so it must clearly exceed {@code readBlock}
     * @param maxDeliveries         a job delivered this many times without being handled (poison: it fails every
     *                              time) is acknowledged and deleted on its next claim ({@code jobs_dead_lettered});
     *                              the reconciler re-enqueues the order later if it is still waiting
     * @param claimBatchSize        XAUTOCLAIM COUNT per claim call
     * @param breakerOpenWait       a consumer's pause before it looks again while the Redis breaker is not CLOSED
     * @param consumerBackoffInitial first pause of a consumer after a failed poll (doubles per failure) ...
     * @param consumerBackoffMax    ... up to this
     * @param maxBatchesPerTick     expiry batches (of {@code expiryBatchSize}) and rider-orders repair pages (of
     *                              {@code reconcileBatchSize} riders) handled per tick before yielding
     * @param minRetryDelay         shortest delay of a retry scheduled for the D19(b) fallback moment
     * @param riderOrdersRepairInterval delay between repairs of the {@code rider:{id}:orders} sets from Postgres
     * @param consumerPrefix        consumer-name prefix of this instance in the {@code dispatchers} group (names are
     *                              {@code <prefix>-<index>}); blank = the host name. Two instances on one host that
     *                              share a Redis must set different prefixes ({@code DISPATCH_CONSUMER_PREFIX})
     */
    public record Dispatch(@DefaultValue("30s") Duration offerTtl,
                           @DefaultValue("60s") Duration riderOffline,
                           @DefaultValue("8") int workers,
                           @DefaultValue({"3", "5", "8"}) List<Double> radiiKm,
                           @DefaultValue("50") int candidateCount,
                           @DefaultValue("400") int maxCandidateCount,
                           @DefaultValue("10") int maxOfferAttempts,
                           @DefaultValue("5s") Duration retryDelay,
                           @DefaultValue("60s") Duration retryEventInterval,
                           @DefaultValue("2m") Duration reofferCooldown,
                           @DefaultValue("15s") Duration unpingedFallbackAfter,
                           @DefaultValue("1s") Duration expirySweepInterval,
                           @DefaultValue("200") int expiryBatchSize,
                           @DefaultValue("1s") Duration delayedPollInterval,
                           @DefaultValue("5s") Duration reconcileInterval,
                           @DefaultValue("10s") Duration reconcileMinAge,
                           @DefaultValue("200") int reconcileBatchSize,
                           @DefaultValue("30s") Duration claimMinIdle,
                           @DefaultValue("5s") Duration claimInterval,
                           @DefaultValue("200ms") Duration readBlock,
                           @DefaultValue("100000") long streamMaxLen,
                           @DefaultValue("5s") Duration workerShutdownTimeout,
                           @DefaultValue("2s") Duration consumerCommandTimeout,
                           @DefaultValue("5") int maxDeliveries,
                           @DefaultValue("50") int claimBatchSize,
                           @DefaultValue("500ms") Duration breakerOpenWait,
                           @DefaultValue("100ms") Duration consumerBackoffInitial,
                           @DefaultValue("2s") Duration consumerBackoffMax,
                           @DefaultValue("20") int maxBatchesPerTick,
                           @DefaultValue("100ms") Duration minRetryDelay,
                           @DefaultValue("60s") Duration riderOrdersRepairInterval,
                           @DefaultValue("") String consumerPrefix) {

        public static final int MAX_WORKERS = 64;
        public static final int MAX_BATCH = 5_000;
        public static final double MAX_RADIUS_KM = 50;
        /** {@code consumerCommandTimeout} must exceed {@code readBlock} by at least this much (late replies). */
        public static final Duration MIN_READ_TIMEOUT_MARGIN = Duration.ofMillis(500);
        public static final int MAX_DELIVERIES_LIMIT = 100;
        private static final Pattern CONSUMER_PREFIX = Pattern.compile(
                "[A-Za-z0-9._-]{0,64}");

        public Dispatch {
            offerTtl = orDefault(offerTtl, Duration.ofSeconds(30));
            riderOffline = orDefault(riderOffline, Duration.ofSeconds(60));
            radiiKm = radiiKm == null || radiiKm.isEmpty() ? List.of(3.0, 5.0, 8.0) : List.copyOf(radiiKm);
            retryDelay = orDefault(retryDelay, Duration.ofSeconds(5));
            retryEventInterval = orDefault(retryEventInterval, Duration.ofSeconds(60));
            reofferCooldown = orDefault(reofferCooldown, Duration.ofMinutes(2));
            unpingedFallbackAfter = orDefault(unpingedFallbackAfter, Duration.ofSeconds(15));
            expirySweepInterval = orDefault(expirySweepInterval, Duration.ofSeconds(1));
            delayedPollInterval = orDefault(delayedPollInterval, Duration.ofSeconds(1));
            reconcileInterval = orDefault(reconcileInterval, Duration.ofSeconds(5));
            reconcileMinAge = orDefault(reconcileMinAge, Duration.ofSeconds(10));
            claimMinIdle = orDefault(claimMinIdle, Duration.ofSeconds(30));
            claimInterval = orDefault(claimInterval, Duration.ofSeconds(5));
            readBlock = orDefault(readBlock, Duration.ofMillis(200));
            workerShutdownTimeout = orDefault(workerShutdownTimeout, Duration.ofSeconds(5));
            consumerCommandTimeout = orDefault(consumerCommandTimeout, Duration.ofSeconds(2));
            breakerOpenWait = orDefault(breakerOpenWait, Duration.ofMillis(500));
            consumerBackoffInitial = orDefault(consumerBackoffInitial, Duration.ofMillis(100));
            consumerBackoffMax = orDefault(consumerBackoffMax, Duration.ofSeconds(2));
            minRetryDelay = orDefault(minRetryDelay, Duration.ofMillis(100));
            riderOrdersRepairInterval = orDefault(riderOrdersRepairInterval, Duration.ofSeconds(60));
            consumerPrefix = consumerPrefix == null ? "" : consumerPrefix.strip();

            positive(offerTtl, "app.dispatch.offer-ttl (OFFER_TTL_SECONDS)");
            positive(riderOffline, "app.dispatch.rider-offline (RIDER_OFFLINE_SECONDS)");
            if (workers < 1 || workers > MAX_WORKERS) {
                throw new IllegalArgumentException("app.dispatch.workers (DISPATCH_WORKERS) must be in 1.." + MAX_WORKERS);
            }
            double previous = 0;
            for (Double r : radiiKm) {
                if (r == null || !(r > previous) || r > MAX_RADIUS_KM) {
                    throw new IllegalArgumentException("app.dispatch.radii-km must be strictly increasing, positive "
                            + "and at most " + MAX_RADIUS_KM + " km");
                }
                previous = r;
            }
            if (maxCandidateCount < 1 || maxCandidateCount > MAX_BATCH) {
                throw new IllegalArgumentException("app.dispatch.max-candidate-count must be in 1.." + MAX_BATCH);
            }
            if (candidateCount < 1 || candidateCount > maxCandidateCount) {
                throw new IllegalArgumentException("app.dispatch.candidate-count must be in 1..max-candidate-count");
            }
            if (maxOfferAttempts < 1) {
                throw new IllegalArgumentException("app.dispatch.max-offer-attempts must be at least 1");
            }
            positive(retryDelay, "app.dispatch.retry-delay");
            positive(retryEventInterval, "app.dispatch.retry-event-interval");
            notNegative(reofferCooldown, "app.dispatch.reoffer-cooldown");
            notNegative(unpingedFallbackAfter, "app.dispatch.unpinged-fallback-after");
            positive(expirySweepInterval, "app.dispatch.expiry-sweep-interval");
            positive(delayedPollInterval, "app.dispatch.delayed-poll-interval");
            positive(reconcileInterval, "app.dispatch.reconcile-interval");
            if (reconcileMinAge.compareTo(retryDelay) <= 0) {
                throw new IllegalArgumentException("app.dispatch.reconcile-min-age must be longer than retry-delay "
                        + "(an order waiting for its retry must not be re-enqueued by the reconciler)");
            }
            positive(claimMinIdle, "app.dispatch.claim-min-idle");
            positive(claimInterval, "app.dispatch.claim-interval");
            if (readBlock.isNegative() || readBlock.isZero() || readBlock.compareTo(Duration.ofSeconds(10)) > 0) {
                throw new IllegalArgumentException("app.dispatch.read-block must be in (0, 10s]");
            }
            if (consumerCommandTimeout.compareTo(readBlock.plus(MIN_READ_TIMEOUT_MARGIN)) < 0) {
                throw new IllegalArgumentException("app.dispatch.consumer-command-timeout (" + consumerCommandTimeout
                        + ") must exceed app.dispatch.read-block (" + readBlock + ") by at least "
                        + MIN_READ_TIMEOUT_MARGIN.toMillis() + " ms (a late XREADGROUP reply strands the entry)");
            }
            if (maxDeliveries < 1 || maxDeliveries > MAX_DELIVERIES_LIMIT) {
                throw new IllegalArgumentException("app.dispatch.max-deliveries must be in 1.." + MAX_DELIVERIES_LIMIT);
            }
            if (claimBatchSize < 1 || claimBatchSize > 1_000) {
                throw new IllegalArgumentException("app.dispatch.claim-batch-size must be in 1..1000");
            }
            positive(breakerOpenWait, "app.dispatch.breaker-open-wait");
            positive(consumerBackoffInitial, "app.dispatch.consumer-backoff-initial");
            if (consumerBackoffMax.compareTo(consumerBackoffInitial) < 0) {
                throw new IllegalArgumentException(
                        "app.dispatch.consumer-backoff-max must be >= app.dispatch.consumer-backoff-initial");
            }
            if (maxBatchesPerTick < 1 || maxBatchesPerTick > 1_000) {
                throw new IllegalArgumentException("app.dispatch.max-batches-per-tick must be in 1..1000");
            }
            positive(minRetryDelay, "app.dispatch.min-retry-delay");
            if (minRetryDelay.compareTo(retryDelay) > 0) {
                throw new IllegalArgumentException("app.dispatch.min-retry-delay must not exceed retry-delay");
            }
            positive(riderOrdersRepairInterval, "app.dispatch.rider-orders-repair-interval");
            if (!CONSUMER_PREFIX.matcher(consumerPrefix).matches()) {
                throw new IllegalArgumentException("app.dispatch.consumer-prefix (DISPATCH_CONSUMER_PREFIX) may only "
                        + "contain letters, digits, '.', '_' and '-' (at most 64)");
            }
            for (int batch : new int[] {expiryBatchSize, reconcileBatchSize}) {
                if (batch < 1 || batch > MAX_BATCH) {
                    throw new IllegalArgumentException(
                            "app.dispatch.expiry-batch-size / reconcile-batch-size must be in 1.." + MAX_BATCH);
                }
            }
            if (streamMaxLen < 1_000) {
                throw new IllegalArgumentException("app.dispatch.stream-max-len must be at least 1000");
            }
            positive(workerShutdownTimeout, "app.dispatch.worker-shutdown-timeout");
        }

        /** The widest search radius (the last of {@code radii-km}). */
        public double maxRadiusKm() {
            return radiiKm.getLast();
        }

        private static Duration orDefault(Duration value, Duration fallback) {
            return value == null ? fallback : value;
        }

        private static void positive(Duration value, String name) {
            if (value.isNegative() || value.isZero()) {
                throw new IllegalArgumentException(name + " must be a positive duration");
            }
        }

        private static void notNegative(Duration value, String name) {
            if (value.isNegative()) {
                throw new IllegalArgumentException(name + " must not be negative");
            }
        }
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
     * second app context (e.g. StartupResetIT) can boot without starting them. Exception: {@code TrackingHub}'s
     * heartbeat, which serves this instance's own open streams and does nothing without any.
     */
    public record Workers(@DefaultValue("true") boolean enabled) {
    }

    /**
     * Live tracking (step 6, PRD §3.6).
     *
     * @param heartbeatInterval      SSE {@code : heartbeat} comment interval (keeps proxies from closing idle streams)
     * @param emitterTimeout         how long one SSE connection may stay open; the client (EventSource) reconnects
     * @param roadFactor             straight-line distance × this = estimated road distance (PRD: 1.3)
     * @param handover               fixed time added before pickup for the restaurant handover (PRD: 2 min)
     * @param etaPushThreshold       an {@code eta} event is pushed only when the ETA moved at least this much
     * @param maxSubscribersPerOrder open SSE connections allowed per order on one instance (protects memory)
     * @param trailTtl               how long {@code order:{id}:trail} outlives the order's last ping (bounds Redis memory)
     * @param etaBreachInterval      how often orders past {@code promised_at} are looked for ({@code ETA_BREACHED})
     * @param etaBreachBatchSize     orders marked per check at most; the rest wait for the next one
     */
    public record Tracking(@DefaultValue("15s") Duration heartbeatInterval,
                           @DefaultValue("30m") Duration emitterTimeout,
                           @DefaultValue("1.3") double roadFactor,
                           @DefaultValue("2m") Duration handover,
                           @DefaultValue("15s") Duration etaPushThreshold,
                           @DefaultValue("20") int maxSubscribersPerOrder,
                           @DefaultValue("2h") Duration trailTtl,
                           @DefaultValue("15s") Duration etaBreachInterval,
                           @DefaultValue("200") int etaBreachBatchSize) {

        public static final Tracking DEFAULTS = new Tracking(Duration.ofSeconds(15), Duration.ofMinutes(30), 1.3,
                Duration.ofMinutes(2), Duration.ofSeconds(15), 20, Duration.ofHours(2), Duration.ofSeconds(15), 200);

        public Tracking {
            positive(heartbeatInterval, "app.tracking.heartbeat-interval");
            positive(emitterTimeout, "app.tracking.emitter-timeout");
            if (!(roadFactor >= 1 && roadFactor <= 3)) {
                throw new IllegalArgumentException("app.tracking.road-factor must be in 1..3");
            }
            if (handover == null || handover.isNegative()) {
                throw new IllegalArgumentException("app.tracking.handover must be >= 0");
            }
            if (etaPushThreshold == null || etaPushThreshold.isNegative()) {
                throw new IllegalArgumentException("app.tracking.eta-push-threshold must be >= 0");
            }
            if (maxSubscribersPerOrder < 1) {
                throw new IllegalArgumentException("app.tracking.max-subscribers-per-order must be >= 1");
            }
            positive(trailTtl, "app.tracking.trail-ttl");
            positive(etaBreachInterval, "app.tracking.eta-breach-interval");
            if (etaBreachBatchSize < 1) {
                throw new IllegalArgumentException("app.tracking.eta-breach-batch-size must be >= 1");
            }
        }

        private static void positive(Duration value, String name) {
            if (value == null || value.isNegative() || value.isZero()) {
                throw new IllegalArgumentException(name + " must be a positive duration");
            }
        }
    }

    private static void require(boolean ok, String message) {
        if (!ok) {
            throw new IllegalArgumentException(message);
        }
    }

    /**
     * Token buckets per token subject (step 7, PRD §3.9, D5). A caller may send {@code burst} requests at once and
     * {@code per-second} sustained; more is 429 {@code RATE_LIMITED}. Webhook, eval and read endpoints are not limited.
     *
     * @param ordersBurst large enough for a load test that places all its orders at once as one customer
     */
    public record RateLimit(@DefaultValue("true") boolean enabled,
                            @DefaultValue("10") double ordersPerSecond,
                            @DefaultValue("300") int ordersBurst,
                            @DefaultValue("2") double pingsPerSecond,
                            @DefaultValue("20") int pingsBurst,
                            @DefaultValue("10") int supportPerMinute) {

        public RateLimit {
            require(ordersPerSecond > 0 && ordersPerSecond <= 1e6, "app.rate-limit.orders-per-second must be > 0");
            require(ordersBurst >= 1, "app.rate-limit.orders-burst must be >= 1");
            require(pingsPerSecond > 0 && pingsPerSecond <= 1e6, "app.rate-limit.pings-per-second must be > 0");
            require(pingsBurst >= 1, "app.rate-limit.pings-burst must be >= 1");
            require(supportPerMinute >= 1, "app.rate-limit.support-per-minute must be >= 1");
        }
    }

    /**
     * Surge (step 7, PRD §3.9): demand / supply around each geohash-6 cell.
     *
     * @param interval      how often the hot cells are recomputed; a result older than three intervals is ignored
     * @param threshold     surge starts above this many waiting orders per available rider
     * @param fullRatio     the multiplier reaches {@code maxMultiplier} at this ratio
     * @param minOrders     fewer waiting orders than this never surge (one order and no rider is not high demand)
     * @param maxRadiusKm   dispatch also searches this radius for a pickup in a hot cell (when above the normal maximum)
     */
    public record Surge(@DefaultValue("true") boolean enabled,
                        @DefaultValue("10s") Duration interval,
                        @DefaultValue("1.5") double threshold,
                        @DefaultValue("3.0") double fullRatio,
                        @DefaultValue("1.5") double maxMultiplier,
                        @DefaultValue("3") int minOrders,
                        @DefaultValue("12") double maxRadiusKm) {

        public Surge {
            require(interval != null && interval.toMillis() > 0, "app.surge.interval must be a positive duration");
            require(threshold > 0, "app.surge.threshold must be > 0");
            require(fullRatio > threshold, "app.surge.full-ratio must be above app.surge.threshold");
            require(maxMultiplier >= 1.1 && maxMultiplier <= 5, "app.surge.max-multiplier must be in 1.1..5");
            require(minOrders >= 1, "app.surge.min-orders must be >= 1");
            require(maxRadiusKm > 0 && maxRadiusKm <= 100, "app.surge.max-radius-km must be in (0, 100]");
        }
    }

    /**
     * Batching (step 7, PRD §3.9): prefer a rider who already carries an order going the same way.
     *
     * @param pickupRadiusM     the new pickup is at most this far from the carried order's pickup (or from the rider,
     *                          once that order was picked up)
     * @param maxBearingDegrees the two dropoffs lie at most this far apart in direction, seen from the new pickup
     * @param maxDetourM        extra distance of serving both, compared with going straight to the farther dropoff
     * @param bonusM            such a rider is ranked as if it were this much closer (twice this in a surge cell)
     */
    public record Batching(@DefaultValue("true") boolean enabled,
                           @DefaultValue("500") double pickupRadiusM,
                           @DefaultValue("45") double maxBearingDegrees,
                           @DefaultValue("2000") double maxDetourM,
                           @DefaultValue("1500") double bonusM) {

        public Batching {
            require(pickupRadiusM >= 0, "app.batching.pickup-radius-m must be >= 0");
            require(maxBearingDegrees >= 0 && maxBearingDegrees <= 180,
                    "app.batching.max-bearing-degrees must be in 0..180");
            require(maxDetourM >= 0, "app.batching.max-detour-m must be >= 0");
            require(bonusM >= 0, "app.batching.bonus-m must be >= 0");
        }
    }

    /**
     * AI support and delay classification (step 10, PRD §3.8).
     *
     * @param slowPayment    a payment that took longer than this delayed the order
     * @param slowAccept     a restaurant that took longer than this to accept delayed the order
     * @param slowAssign     no rider within this time after READY delayed the order
     * @param offerTimeouts  this many expired offers delayed the order
     * @param farPickupM     the assigned rider started farther than this from the restaurant
     * @param longDistanceM  restaurant to customer, straight line, farther than this is a long trip
     * @param stalledFor     a rider that moved less than {@code stalledWithinM} for this long is stalled
     * @param maxListed      unfinished orders looked at by {@code GET /api/admin/delays}
     */
    public record Support(@DefaultValue("5m") Duration slowPayment,
                          @DefaultValue("5m") Duration slowAccept,
                          @DefaultValue("2m") Duration slowAssign,
                          @DefaultValue("2") int offerTimeouts,
                          @DefaultValue("3000") int farPickupM,
                          @DefaultValue("5000") int longDistanceM,
                          @DefaultValue("3m") Duration stalledFor,
                          @DefaultValue("50") int stalledWithinM,
                          @DefaultValue("200") int maxListed,
                          @DefaultValue Llm llm) {

        public Support {
            positive(slowPayment, "slow-payment");
            positive(slowAccept, "slow-accept");
            positive(slowAssign, "slow-assign");
            positive(stalledFor, "stalled-for");
            require(offerTimeouts >= 1, "app.support.offer-timeouts must be >= 1");
            require(farPickupM > 0, "app.support.far-pickup-m must be > 0");
            require(longDistanceM > 0, "app.support.long-distance-m must be > 0");
            require(stalledWithinM > 0, "app.support.stalled-within-m must be > 0");
            require(maxListed >= 1 && maxListed <= 1000, "app.support.max-listed must be in 1..1000");
        }

        private static void positive(Duration value, String name) {
            require(value != null && value.toMillis() > 0, "app.support." + name + " must be a positive duration");
        }
    }

    /**
     * Any chat-completions API in the OpenAI format (Groq by default; xAI Grok = another base URL, model and key).
     * Without an {@code apiKey} no LLM is called and every answer comes from the template.
     *
     * @param timeout         limit of one HTTP call
     * @param budget          no further call is started after this much time for one question
     * @param maxToolCalls    tool calls per question; a model that wants more is looping
     * @param maxTokens       completion limit per call, including the model's reasoning
     * @param reasoningEffort sent as {@code reasoning_effort}; empty = not sent (models that do not know it)
     * @param memoryMessages  questions and answers of a conversation sent along with the next question
     * @param memoryTtl       how long a conversation is remembered after its last message
     */
    public record Llm(@DefaultValue("https://api.groq.com/openai/v1") String baseUrl,
                      @DefaultValue("") String apiKey,
                      @DefaultValue("openai/gpt-oss-120b") String model,
                      @DefaultValue("5s") Duration timeout,
                      @DefaultValue("8s") Duration budget,
                      @DefaultValue("8") int maxToolCalls,
                      @DefaultValue("1024") int maxTokens,
                      @DefaultValue("low") String reasoningEffort,
                      @DefaultValue("10") int memoryMessages,
                      @DefaultValue("30m") Duration memoryTtl) {

        public Llm {
            require(baseUrl != null && baseUrl.matches("https?://.+"),
                    "app.support.llm.base-url (LLM_BASE_URL) must be an http(s) URL");
            require(model != null && !model.isBlank(), "app.support.llm.model (LLM_MODEL) must be set");
            require(timeout != null && timeout.toMillis() > 0, "app.support.llm.timeout must be a positive duration");
            require(budget != null && budget.toMillis() > 0, "app.support.llm.budget must be a positive duration");
            require(maxToolCalls >= 1 && maxToolCalls <= 20, "app.support.llm.max-tool-calls must be in 1..20");
            require(memoryMessages >= 2 && memoryMessages <= 50, "app.support.llm.memory-messages must be in 2..50");
            require(memoryTtl != null && memoryTtl.toMillis() > 0,
                    "app.support.llm.memory-ttl must be a positive duration");
            require(maxTokens >= 100, "app.support.llm.max-tokens must be >= 100");
            apiKey = apiKey == null ? "" : apiKey.trim();
        }

        public boolean enabled() {
            return !apiKey.isEmpty();
        }

        @Override
        public String toString() {
            return "Llm[baseUrl=" + baseUrl + ", model=" + model + ", apiKey=" + (enabled() ? "****" : "none") + "]";
        }
    }
}
