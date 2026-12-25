package com.tomato.live.tracking;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import com.tomato.live.common.security.Role;
import com.tomato.live.testsupport.SseClient;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.TestPropertySource;

/**
 * Per-order stream limit, heartbeat and slot release, with 2 streams per order and a 200 ms heartbeat (a dead client is
 * only noticed by the next write). Workers off: this second context must not sweep the shared database.
 */
@TestPropertySource(properties = {
        "app.workers.enabled=false",
        "app.tracking.max-subscribers-per-order=2",
        "app.tracking.heartbeat-interval=200ms"
})
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
class TrackLimitsIT extends TrackITBase {

    @BeforeEach
    void noStreamsOfAnEarlierTest() {
        awaitBreakerClosed();
        awaitOpenStreams(0);
    }

    private void awaitOpenStreams(int n) {
        await().atMost(WAIT).untilAsserted(() -> assertThat(hub.openStreams()).isEqualTo(n));
    }

    @Test
    void oneStreamTooManyIs429AndTheOpenOnesKeepWorking() {
        UUID rider = insertRider(2);
        UUID order = heldOrder(rider, "PICKED_UP");
        UUID otherOrder = heldOrder(rider, "PICKED_UP");
        try (SseClient a = openLive(order); SseClient b = openLive(order)) {
            ApiResponse refused = get(track(order), adminToken());
            assertErrorEnvelope(refused, 429, "RATE_LIMITED");
            assertThat(refused.error().get("details").get("order_id").asString()).isEqualTo(order.toString());
            try (SseClient sse = open(order)) {
                assertThat(sse.status()).as("an SSE client gets the envelope too").isEqualTo(429);
                assertThat(sse.contentType()).startsWith("application/json");
            }
            assertThat(hub.openStreams()).isEqualTo(2);

            try (SseClient c = openLive(otherOrder)) { // the limit is per order
                assertThat(ping(rider, 12.975, 77.595).status()).isEqualTo(202);
                a.await("location", WAIT);
                b.await("location", WAIT);
                c.await("location", WAIT);
            }
        }
    }

    @Test
    void aClientThatDisconnectsFreesItsSlotAndTheOtherStreamLivesOn() {
        UUID rider = insertRider(2);
        UUID order = heldOrder(rider, "PICKED_UP");
        try (SseClient stays = openLive(order)) {
            SseClient leaves = openLive(order);
            assertThat(hub.openStreams()).isEqualTo(2);

            leaves.close();
            awaitOpenStreams(1);

            try (SseClient replacement = openLive(order)) {
                assertThat(ping(rider, 12.975, 77.595).status()).isEqualTo(202);
                stays.await("location", WAIT);
                replacement.await("location", WAIT);
            }
        }
        awaitOpenStreams(0);
        assertThat(hub.trackedOrders()).isZero();
    }

    @Test
    void anIdleStreamGetsHeartbeatCommentsAndNoEvents() {
        UUID order = insertOrder(insertUser(Role.CUSTOMER), insertRestaurant(), null, "PLACED",
                "track-" + UUID.randomUUID());
        try (SseClient sse = openLive(order)) {
            await().atMost(WAIT).untilAsserted(() -> assertThat(sse.comments()).isGreaterThanOrEqualTo(3));
            assertThat(sse.seen()).extracting(SseClient.Event::name).containsExactly("snapshot");
            assertThat(sse.foreignLines()).isEmpty();
        }
    }
}
