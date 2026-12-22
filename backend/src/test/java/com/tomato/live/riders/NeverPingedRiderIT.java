package com.tomato.live.riders;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import com.tomato.live.common.config.RedisKeys;
import com.tomato.live.riders.repository.LocationStore.Nearby;
import com.tomato.live.riders.service.RiderPresenceService.SweepResult;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.test.context.TestPropertySource;
import tools.jackson.databind.JsonNode;

/**
 * D19 part (a): an eval-seeded rider that has never pinged stays online for {@code never-pinged-offline-after}
 * instead of the offline window; one ping puts it on the normal window; never-pinged riders never hold up the
 * sweep of riders that are really due.
 * <p>
 * Own context with short windows (offline 2 s, never pinged 6 s) and a tiny sweep (batch 2, one round per call),
 * workers OFF: this class drives {@code sweepOnce()} itself, and a cached context must not sweep the shared
 * Redis with a 2 s window behind later test classes. The main context's workers (60 s window) cannot take these
 * riders within a test. Every test starts from an empty liveness index (only this class runs meanwhile; tests
 * run sequentially), so sweep slots are counted deterministically.
 */
@TestPropertySource(properties = {
        "app.dispatch.rider-offline=2s",
        "app.riders.never-pinged-offline-after=6s",
        "app.riders.batch-size=2",
        "app.riders.max-rounds-per-tick=1",
        "app.workers.enabled=false"
})
class NeverPingedRiderIT extends RidersITBase {

    private long offlineMs;
    private long neverPingedMs;

    @BeforeEach
    void emptyLivenessIndex() {
        offlineMs = properties.dispatch().riderOffline().toMillis();
        neverPingedMs = properties.riders().neverPingedOfflineAfter().toMillis();
        assertThat(offlineMs).isEqualTo(2_000);
        assertThat(neverPingedMs).isEqualTo(6_000);
        assertThat(properties.riders().batchSize()).isEqualTo(2);
        redis.delete(List.of(RedisKeys.RIDERS_LAST_SEEN, RedisKeys.RIDERS_GEO, RedisKeys.RIDERS_CAME_ONLINE));
    }

    // ------------------------------------------------------------------ never pinged: the long window

    @Test
    void aNeverPingedEvalRiderOutlivesTheOfflineWindowAndGoesOfflineOnceAfterTheNeverPingedWindow() {
        double lat = -20 - Math.random();
        double lng = 50 + Math.random();
        JsonNode body = evalActors(1, lat, lng);
        UUID rider = riderIds(body).get(0);
        long seededAt = pgLastSeenMs(rider);
        assertThat(hash(rider)).doesNotContainKey("ts").containsEntry("seeded_at", Long.toString(seededAt));
        assertThat(lastSeen(rider)).as("liveness deadline = seed + (never pinged - offline window)")
                .isEqualTo((double) (seededAt + neverPingedMs - offlineMs));
        UUID order = insertOrder(id(body, "customers"), id(body, "restaurants"), rider, "READY",
                UUID.randomUUID().toString());
        redis.opsForSet().add(RedisKeys.riderOrders(rider), order.toString());

        // past the normal offline window (+1 s), well inside the never-pinged one
        awaitRedisTime(seededAt + offlineMs + 1_000);
        SweepResult early = presence.sweepOnce();
        long afterEarlySweep = redisNowMs();
        assertThat(afterEarlySweep).as("the check ran before the never-pinged deadline (slow machine?)")
                .isLessThan(seededAt + neverPingedMs);
        assertThat(early.swept()).doesNotContain(rider);
        assertThat(lastSeen(rider)).as("still live in riders:last_seen").isNotNull();
        assertThat(geo(rider)).as("still in riders:geo").isNotNull();
        assertThat(store.nearest(lat, lng, 2_100, 100)).extracting(Nearby::riderId).contains(rider);
        assertThat(pgOnline(rider)).as("still online in Postgres").isTrue();
        assertThat(offlineEvents(order)).isEmpty();

        // after the never-pinged window: swept like any due rider (Redis, Postgres, one event)
        AtomicReference<SweepResult> taking = new AtomicReference<>();
        AtomicLong redisTimeAfter = new AtomicLong();
        await().atMost(Duration.ofSeconds(20)).pollInterval(Duration.ofMillis(200)).until(() -> {
            SweepResult r = presence.sweepOnce();
            if (r.swept().contains(rider)) {
                taking.set(r);
                redisTimeAfter.set(redisNowMs());
            }
            return lastSeen(rider) == null;
        });
        assertThat(taking.get()).as("our sweep took it").isNotNull();
        assertThat(taking.get().neverPinged()).containsExactly(rider);
        assertThat(redisTimeAfter.get()).as("not swept before the never-pinged deadline")
                .isGreaterThan(seededAt + neverPingedMs);
        assertThat(geo(rider)).isNull();
        assertThat(store.nearest(lat, lng, 2_100, 100)).extracting(Nearby::riderId).doesNotContain(rider);
        awaitPgOnline(rider, false);

        List<JsonNode> events = offlineEvents(order);
        assertThat(events).hasSize(1);
        JsonNode payload = events.get(0);
        assertThat(names(payload)).containsExactlyInAnyOrder("rider_id", "last_seen_at", "offline_after_s",
                "never_pinged", "detected_by");
        assertThat(payload.get("rider_id").asString()).isEqualTo(rider.toString());
        assertThat(payload.get("never_pinged").asBoolean()).isTrue();
        assertThat(Instant.parse(payload.get("last_seen_at").asString()).toEpochMilli())
                .as("the seed time, never the shifted (future) deadline score").isEqualTo(seededAt);
        assertThat(payload.get("offline_after_s").asLong()).as("the never-pinged window that applied").isEqualTo(6);
        assertThat(payload.get("detected_by").asString()).isEqualTo("SWEEPER");

        // nothing logs it twice
        presence.sweepOnce();
        presence.reconcileOnce(true);
        assertThat(offlineEvents(order)).hasSize(1);
        assertThat(pgOnline(rider)).isFalse();
    }

    // ------------------------------------------------------------------ one ping: the normal window

    @Test
    void aSeededRiderThatPingsOnceThenGoesSilentIsOfflineAfterTheNormalWindow() {
        double lat = -21 - Math.random();
        double lng = 51 + Math.random();
        JsonNode body = evalActors(1, lat, lng);
        UUID rider = riderIds(body).get(0);
        String token = body.get("riders").get(0).get("token").asString();
        long seededAt = pgLastSeenMs(rider);
        UUID order = insertOrder(id(body, "customers"), id(body, "restaurants"), rider, "READY",
                UUID.randomUUID().toString());
        redis.opsForSet().add(RedisKeys.riderOrders(rider), order.toString());

        ApiResponse ping = post(location(rider), token, "{\"lat\":" + lat + ",\"lng\":" + lng + "}");
        assertThat(ping.status()).as(ping.raw()).isEqualTo(202);
        assertThat(ping.body().get("stored").asBoolean()).isTrue();
        long pingedAt = lastSeen(rider).longValue();
        assertThat(pingedAt).as("the ping's Redis time replaced the shifted deadline")
                .isLessThan(seededAt + neverPingedMs - offlineMs).isGreaterThanOrEqualTo(seededAt);
        assertThat(hash(rider)).as("has pinged = ts; seeded_at stays but does not matter")
                .containsKey("ts").containsEntry("seeded_at", Long.toString(seededAt));
        assertThat(inCameOnline(rider)).as("was live already: no came-online round trip").isFalse();

        AtomicReference<SweepResult> taking = new AtomicReference<>();
        AtomicLong redisTimeAfter = new AtomicLong();
        await().atMost(Duration.ofSeconds(10)).pollInterval(Duration.ofMillis(100)).until(() -> {
            SweepResult r = presence.sweepOnce();
            if (r.swept().contains(rider)) {
                taking.set(r);
                redisTimeAfter.set(redisNowMs());
            }
            return lastSeen(rider) == null;
        });
        assertThat(taking.get()).isNotNull();
        assertThat(taking.get().neverPinged()).as("it pinged").doesNotContain(rider);
        assertThat(redisTimeAfter.get()).as("normal window after the ping")
                .isGreaterThan(pingedAt + offlineMs)
                .as("well before the never-pinged window would have ended").isLessThan(seededAt + neverPingedMs);
        awaitPgOnline(rider, false);

        List<JsonNode> events = offlineEvents(order);
        assertThat(events).hasSize(1);
        JsonNode payload = events.get(0);
        assertThat(payload.get("never_pinged").asBoolean()).isFalse();
        assertThat(Instant.parse(payload.get("last_seen_at").asString()).toEpochMilli()).isEqualTo(pingedAt);
        assertThat(payload.get("offline_after_s").asLong()).isEqualTo(2);
    }

    // ------------------------------------------------------------------ no starvation

    /**
     * More never-pinged riders (5) than one sweep call can take (batch 2 x 1 round) must not delay an ordinary
     * rider that stopped pinging: their liveness deadlines sort AFTER it, so the first sweep call once the
     * ordinary rider is due takes exactly that rider. (A design that keeps never-pinged riders at their seed time
     * and skips them inside the sweep would hand these 2 slots to never-pinged riders on every call.)
     */
    @Test
    void neverPingedRidersBeyondTheSweepBatchDoNotDelayAnOrdinaryRiderThatStoppedPinging() {
        double lat = -22 - Math.random();
        double lng = 52 + Math.random();
        List<UUID> seeded = riderIds(evalActors(5, lat, lng)); // seeded first: older seed time than the ping
        long seededAt = seeded.stream().mapToLong(this::pgLastSeenMs).min().orElseThrow();

        UUID ordinary = newRider(false);
        assertThat(ping(ordinary, lat, lng).status()).isEqualTo(202);
        long pingedAt = lastSeen(ordinary).longValue();
        assertThat(pingedAt).isGreaterThanOrEqualTo(seededAt);
        presence.flushCameOnline();
        awaitPgOnline(ordinary, true);

        awaitRedisTime(pingedAt + offlineMs + 200);
        SweepResult first = presence.sweepOnce(); // ONE call: at most batch-size (2) riders
        assertThat(redisNowMs()).as("checked before the never-pinged riders were due (slow machine?)")
                .isLessThan(seededAt + neverPingedMs);
        assertThat(first.swept()).as("the due rider gets the slot, not the never-pinged ones")
                .containsExactly(ordinary);
        assertThat(first.neverPinged()).isEmpty();
        assertThat(lastSeen(ordinary)).isNull();
        awaitPgOnline(ordinary, false);
        for (UUID id : seeded) {
            assertThat(lastSeen(id)).as("never-pinged %s still live", id).isNotNull();
            assertThat(pgOnline(id)).isTrue();
        }

        // once due, they go too, batch by batch
        List<UUID> sweptLater = new ArrayList<>();
        await().atMost(Duration.ofSeconds(20)).pollInterval(Duration.ofMillis(200)).until(() -> {
            SweepResult r = presence.sweepOnce();
            assertThat(r.swept()).hasSizeLessThanOrEqualTo(2);
            sweptLater.addAll(r.neverPinged());
            return seeded.stream().allMatch(id -> lastSeen(id) == null);
        });
        assertThat(sweptLater).containsExactlyInAnyOrderElementsOf(seeded);
        seeded.forEach(id -> awaitPgOnline(id, false));
    }

    // ------------------------------------------------------------------ helpers

    private JsonNode evalActors(int riders, double lat, double lng) {
        ApiResponse res = post("/api/eval/actors", null, "{\"riders\":" + riders + ",\"restaurants\":1,"
                + "\"customers\":1,\"near\":{\"lat\":" + lat + ",\"lng\":" + lng + "},\"rider_capacity\":2}");
        assertThat(res.status()).as(res.raw()).isEqualTo(200);
        return res.body();
    }

    private static List<UUID> riderIds(JsonNode body) {
        List<UUID> ids = new ArrayList<>();
        body.get("riders").forEach(r -> ids.add(UUID.fromString(r.get("id").asString())));
        return ids;
    }

    private static UUID id(JsonNode body, String group) {
        return UUID.fromString(body.get(group).get(0).get("id").asString());
    }

    /** Postgres {@code last_seen_at} of an eval rider = the Redis-clock seed instant (epoch ms). */
    private long pgLastSeenMs(UUID riderId) {
        return jdbc.sql("SELECT floor(extract(epoch FROM last_seen_at) * 1000)::bigint FROM riders WHERE id = :id")
                .param("id", riderId).query(Long.class).single();
    }

    /** Polls the Redis clock (the liveness clock) until it reaches {@code epochMs}; no fixed sleep. */
    private void awaitRedisTime(long epochMs) {
        await().atMost(Duration.ofSeconds(15)).pollInterval(Duration.ofMillis(50))
                .until(() -> redisNowMs() >= epochMs);
    }

    private List<JsonNode> offlineEvents(UUID orderId) {
        return jdbc.sql("""
                        SELECT payload::text FROM order_events
                        WHERE order_id = :id AND type = 'RIDER_WENT_OFFLINE' ORDER BY seq
                        """).param("id", orderId).query(String.class).list().stream()
                .map(jsonMapper::readTree).toList();
    }
}
