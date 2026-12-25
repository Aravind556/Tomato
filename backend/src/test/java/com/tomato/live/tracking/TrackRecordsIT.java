package com.tomato.live.tracking;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import com.tomato.live.common.config.RedisKeys;
import com.tomato.live.common.security.Role;
import com.tomato.live.tracking.service.EtaBreachMonitor;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.stream.IntStream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.domain.Range;
import org.springframework.data.redis.connection.stream.MapRecord;
import tools.jackson.databind.JsonNode;

/**
 * What step 6 records besides the live stream: {@code eta_seconds} in the order JSON, the rider trail and the
 * {@code ETA_BREACHED} event. The scheduled breach check also runs in this context, so assertions are on end states.
 */
class TrackRecordsIT extends TrackITBase {

    @Autowired
    private EtaBreachMonitor breaches;

    private JsonNode order(UUID id) {
        ApiResponse res = get("/api/orders/" + id, adminToken());
        assertThat(res.status()).as(res.raw()).isEqualTo(200);
        return res.body();
    }

    private List<MapRecord<String, Object, Object>> trail(UUID order) {
        return redis.opsForStream().range(RedisKeys.orderTrail(order), Range.unbounded());
    }

    private void promise(UUID order, String offset) {
        jdbc.sql("UPDATE orders SET promised_at = now() + CAST(:offset AS interval) WHERE id = :id")
                .param("offset", offset).param("id", order).update();
    }

    private int breachEvents(UUID order) {
        return jdbc.sql("SELECT count(*) FROM order_events WHERE order_id = :id AND type = 'ETA_BREACHED'")
                .param("id", order).query(Integer.class).single();
    }

    // ------------------------------------------------------------------ eta_seconds

    @Test
    void theOrderJsonHasAnEtaWhileTheRiderIsOnTheWay() {
        awaitBreakerClosed();
        UUID rider = insertRider(2);
        UUID toPickup = heldOrder(rider, "READY");
        UUID toDropoff = heldOrder(rider, "PICKED_UP");
        assertThat(order(toPickup).get("eta_seconds").isNull()).as("no position yet").isTrue();

        assertThat(ping(rider, 12.975, 77.595).status()).isEqualTo(202);

        assertThat(order(toPickup).get("eta_seconds").asLong()).isGreaterThan(120); // the handover alone is 120 s
        assertThat(order(toDropoff).get("eta_seconds").asLong()).isPositive();
    }

    @ParameterizedTest
    @ValueSource(strings = {"DELIVERED", "CANCELLED"})
    void aFinishedOrderHasNoEta(String status) {
        awaitBreakerClosed();
        UUID rider = insertRider(2);
        UUID order = heldOrder(rider, status);
        ping(rider, 12.975, 77.595);

        assertThat(order(order).get("eta_seconds").isNull()).isTrue();
    }

    // ------------------------------------------------------------------ trail

    @Test
    void everyStoredPingIsAppendedToTheTrailOfEachHeldOrder() {
        awaitBreakerClosed();
        UUID rider = insertRider(2);
        UUID first = heldOrder(rider, "READY");
        UUID second = heldOrder(rider, "PICKED_UP");
        long now = System.currentTimeMillis();

        ping(rider, 12.975, 77.595, now - 2000);
        ping(rider, 12.976, 77.596, now - 1000);
        ping(rider, 12.9, 77.5, now - 5000); // out of order: not stored, so not in the trail

        for (UUID order : List.of(first, second)) {
            List<MapRecord<String, Object, Object>> entries = trail(order);
            assertThat(entries).extracting(e -> e.getValue().get("ts"))
                    .containsExactly(Long.toString(now - 2000), Long.toString(now - 1000));
            assertThat(entries.getLast().getValue()).containsEntry("lat", "12.976").containsEntry("lng", "77.596");
            assertThat(redis.getExpire(RedisKeys.orderTrail(order))).as("TTL in seconds")
                    .isBetween(1L, properties.tracking().trailTtl().toSeconds());
        }
    }

    @Test
    void aRiderWithoutAnOrderLeavesNoTrailAndTheTrailStopsAfterDelivery() {
        awaitBreakerClosed();
        UUID rider = insertRider(2);
        UUID order = insertOrder(insertUser(Role.CUSTOMER), insertRestaurant(), null, "READY",
                "track-" + UUID.randomUUID());
        ping(rider, 12.975, 77.595);
        assertThat(trail(order)).isEmpty();

        UUID held = heldOrder(rider, "PICKED_UP");
        ping(rider, 12.976, 77.596);
        assertThat(changeStatus(held, tokenFor(rider, Role.RIDER), "DELIVERED").status()).isEqualTo(200);
        ping(rider, 12.977, 77.597);

        assertThat(trail(held)).hasSize(1);
    }

    @Test
    void theTrailIsCapped() {
        awaitBreakerClosed();
        UUID rider = insertRider(2);
        UUID order = heldOrder(rider, "PICKED_UP");
        long start = System.currentTimeMillis() - 10_000;

        for (int i = 0; i < 800; i++) {
            store.ping(rider, 12.975, 77.595, null, null, start + i);
        }

        // MAXLEN ~ trims whole nodes (100 entries by default), so it may keep a little more than the limit
        assertThat(redis.opsForStream().size(RedisKeys.orderTrail(order)))
                .isBetween(RedisKeys.ORDER_TRAIL_MAXLEN, RedisKeys.ORDER_TRAIL_MAXLEN + 100);
    }

    // ------------------------------------------------------------------ ETA_BREACHED

    @Test
    void anOrderPastItsPromiseGetsExactlyOneEvent() throws Exception {
        UUID rider = insertRider(2);
        UUID late = heldOrder(rider, "PICKED_UP");
        promise(late, "-1 minute");

        int threads = 8;
        CountDownLatch start = new CountDownLatch(1);
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        try {
            List<Future<Integer>> runs = IntStream.range(0, threads).mapToObj(i -> pool.submit(() -> {
                start.await();
                return breaches.checkOnce();
            })).toList();
            start.countDown();
            for (Future<Integer> run : runs) {
                run.get();
            }
        } finally {
            pool.shutdownNow();
        }
        breaches.checkOnce();
        await().atMost(WAIT).until(() -> breachEvents(late) > 0); // the scheduled check may hold the row

        assertThat(breachEvents(late)).isEqualTo(1);
        JsonNode event = null;
        for (JsonNode entry : order(late).get("timeline")) {
            event = entry.get("type").asString().equals("ETA_BREACHED") ? entry : event;
        }
        assertThat(event).isNotNull();
        assertThat(event.get("actor_role").isNull()).as("written by the system").isTrue();
        JsonNode payload = event.get("payload");
        assertThat(names(payload)).containsExactlyInAnyOrder("promised_at", "status", "payment_status", "rider_id");
        assertThat(payload.get("status").asString()).isEqualTo("PICKED_UP");
        assertThat(payload.get("rider_id").asString()).isEqualTo(rider.toString());
    }

    @Test
    void finishedOrdersAndOrdersStillInTimeAreLeftAlone() {
        UUID rider = insertRider(4);
        UUID delivered = heldOrder(rider, "DELIVERED");
        UUID cancelled = heldOrder(rider, "CANCELLED");
        promise(delivered, "-1 minute");
        promise(cancelled, "-1 minute");
        UUID inTime = heldOrder(rider, "READY");
        promise(inTime, "1 hour");

        breaches.checkOnce();

        assertThat(List.of(delivered, cancelled, inTime)).allSatisfy(o -> assertThat(breachEvents(o)).isZero());
    }
}
