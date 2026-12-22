package com.tomato.live.riders;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import com.tomato.live.common.redis.RedisCircuitBreaker;
import com.tomato.live.common.redis.RedisCircuitBreaker.State;
import com.tomato.live.riders.service.RiderPresenceService.TickOutcome;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.core.RedisCallback;
import tools.jackson.databind.JsonNode;

/**
 * D18 end to end against the shared Redis container: {@code CLIENT PAUSE <ms> ALL} makes Redis hang (commands
 * are accepted but not answered) without stopping the container that every other IT uses. Pings then time out
 * (300 ms) → 503, the breaker opens, later pings are shed in a few ms without touching Redis, and after the pause
 * the breaker recovers through a half-open probe. During the outage and right after it, presence workers mark
 * nobody offline (recovery grace).
 */
class RedisBreakerIT extends RidersITBase {

    /** Long enough for "open after 5 timed-out pings, then 10 shed pings" on a slow machine. */
    private static final long PAUSE_MS = 6_000;

    /**
     * Never leave a paused Redis or an OPEN breaker to the next test / class: wait until Redis answers again
     * (also after a failed assertion mid-pause), then wait for a probe to close the shared breaker. The recovery grace this leaves (one offline window) only gates the scheduled
     * {@code *Tick} entry points; every other test drives the {@code *Once} methods. Other cached contexts run no
     * presence workers ({@code EvalDisabledIT} / {@code OrderStatusEventIT} set app.workers.enabled=false), so
     * nothing there touched Redis during the pause.
     */
    @AfterEach
    void redisAndBreakerRestored() {
        unpauseRedis();
        awaitBreakerClosed();
    }

    private void pauseRedis(long ms) {
        redis.execute((RedisCallback<Object>) c -> c.execute("CLIENT",
                "PAUSE".getBytes(StandardCharsets.US_ASCII),
                Long.toString(ms).getBytes(StandardCharsets.US_ASCII),
                "ALL".getBytes(StandardCharsets.US_ASCII)));
    }

    private void unpauseRedis() {
        // A normal client's CLIENT UNPAUSE is itself held until the pause ends, so this is a barrier: it returns
        // once Redis answers again (each attempt meanwhile times out after 300 ms and is retried).
        await().atMost(Duration.ofSeconds(PAUSE_MS / 1000 + 10)).ignoreExceptions().until(() -> {
            redis.execute((RedisCallback<Object>) c -> c.execute("CLIENT",
                    "UNPAUSE".getBytes(StandardCharsets.US_ASCII)));
            return true;
        });
    }

    private long count(String sql) {
        return jdbc.sql(sql).query(Long.class).single();
    }

    private static void assertShedResponse(ApiResponse res) {
        assertErrorEnvelope(res, 503, "SERVICE_UNAVAILABLE");
        String retryAfter = res.headers().getFirst("Retry-After");
        assertThat(retryAfter).as("Retry-After").isNotNull();
        assertThat(Integer.parseInt(retryAfter)).as("jittered Retry-After").isBetween(1, 5);
        assertThat(res.error().get("details").get("retry_after_s").asInt()).isEqualTo(Integer.parseInt(retryAfter));
    }

    @Test
    void aHungRedisShedsPingsWith503ThenRecoversThroughHalfOpenWithARecoveryGrace() {
        awaitBreakerClosed();
        UUID rider = newRider(false);
        assertThat(ping(rider, 12.97, 77.59).status()).isEqualTo(202);
        RedisCircuitBreaker.Snapshot before = breaker.snapshot();

        pauseRedis(PAUSE_MS);
        long pausedAt = System.nanoTime();

        // 1. pings reach the hung Redis, time out and answer 503 until the breaker opens
        int attempts = 0;
        while (breaker.state() != State.OPEN && attempts < 20) {
            attempts++;
            assertShedResponse(ping(rider, 12.97, 77.59));
        }
        assertThat(breaker.state()).as("opened after %d pings", attempts).isEqualTo(State.OPEN);
        assertThat(breaker.snapshot().opens()).isGreaterThan(before.opens());

        // 2. OPEN: shed immediately, without waiting on Redis. Proof = the shed counter (a shed call never reaches
        // Redis); timing is a sanity check on the TOTAL (10 calls that reached the hung Redis would take >= 3000 ms
        // at the 300 ms command timeout), loose enough for one GC pause on a slow laptop.
        long shedBefore = breaker.snapshot().shedByOperation().getOrDefault("ping", 0L);
        long t0 = System.nanoTime();
        for (int i = 0; i < 10; i++) {
            assertShedResponse(ping(rider, 12.97, 77.59));
        }
        long totalMs = (System.nanoTime() - t0) / 1_000_000;
        assertThat(breaker.snapshot().shedByOperation().get("ping") - shedBefore).isEqualTo(10);
        assertThat(totalMs).as("10 shed pings took %d ms in total", totalMs).isLessThan(2_500);

        // eval during the outage: the Redis clock is read BEFORE the insert transaction, so a shed eval is a 503
        // that created nothing (were the JVM / DB clock used instead, the actors would be committed and only the
        // Redis seed after commit would fail)
        long usersBefore = count("SELECT count(*) FROM users");
        ApiResponse eval = post("/api/eval/actors", null,
                "{\"riders\":3,\"restaurants\":1,\"customers\":1,\"near\":{\"lat\":12.97,\"lng\":77.59}}");
        assertShedResponse(eval);
        assertThat(count("SELECT count(*) FROM users")).as("nothing created by a shed eval").isEqualTo(usersBefore);
        assertThat(breaker.snapshot().shedByOperation()).containsKey("time");
        assertThat((System.nanoTime() - pausedAt) / 1_000_000).as("the shed pings ran while Redis was still paused")
                .isLessThan(PAUSE_MS);

        // workers skip while OPEN: nobody is swept, flushed or reconciled
        assertThat(presence.sweepTick()).isEqualTo(TickOutcome.SKIPPED_REDIS_UNAVAILABLE);
        assertThat(presence.reconcileTick()).isEqualTo(TickOutcome.SKIPPED_REDIS_UNAVAILABLE);
        assertThat(presence.flushTick()).isEqualTo(TickOutcome.SKIPPED_REDIS_UNAVAILABLE);

        // admin metrics never touch Redis, so they answer during the outage
        ApiResponse metrics = get("/api/admin/metrics", adminToken());
        assertThat(metrics.status()).isEqualTo(200);
        JsonNode b = metrics.body().get("redis_breaker");
        assertThat(b.get("state").asString()).isIn("OPEN", "HALF_OPEN");
        assertThat(b.get("pings_shed").asLong()).isGreaterThanOrEqualTo(10);

        // 3. after the pause and the cool-down a half-open probe succeeds and the breaker closes
        AtomicReference<ApiResponse> last = new AtomicReference<>();
        await().atMost(Duration.ofSeconds(30)).pollInterval(Duration.ofMillis(250)).until(() -> {
            last.set(ping(rider, 12.97, 77.59));
            return last.get().status() == 202;
        });
        assertThat(breaker.state()).isEqualTo(State.CLOSED);
        assertThat(breaker.snapshot().probes()).isGreaterThan(before.probes());

        // 4. recovery grace: one offline window during which presence workers mark nobody offline
        Duration window = properties.dispatch().riderOffline();
        assertThat(breaker.inRecoveryGrace(window)).isTrue();
        UUID silent = newRider(false);
        assertThat(ping(silent, 12.97, 77.59).status()).isEqualTo(202);
        presence.flushCameOnline();
        awaitPgOnline(silent, true);
        makeStale(silent, window.toMillis() + 30_000); // silent through the outage
        UUID notInRedis = newRider(true); // online in Postgres, its pings were lost while Redis was down

        long sweptBefore = presence.metrics().sweptOffline();
        assertThat(presence.sweepTick()).isEqualTo(TickOutcome.SKIPPED_RECOVERY_GRACE);
        assertThat(presence.reconcileTick()).isEqualTo(TickOutcome.RAN_ONLINE_DIRECTION_ONLY);
        assertThat(presence.metrics().sweptOffline()).as("nobody swept in this instance").isEqualTo(sweptBefore);
        assertThat(lastSeen(silent)).as("not swept during the grace").isNotNull();
        assertThat(pgOnline(silent)).isTrue();
        assertThat(pgOnline(notInRedis)).isTrue();

        ApiResponse after = get("/api/admin/metrics", adminToken());
        assertThat(after.body().get("redis_breaker").get("state").asString()).isEqualTo("CLOSED");
        assertThat(after.body().get("redis_breaker").get("recovery_grace").asBoolean()).isTrue();
    }
}
