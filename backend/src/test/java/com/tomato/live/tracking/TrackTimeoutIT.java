package com.tomato.live.tracking;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import com.tomato.live.testsupport.SseClient;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.TestPropertySource;

/**
 * A stream that reaches {@code emitter-timeout} (30 min in production, 1 s here) ends cleanly, so EventSource
 * reconnects: nothing but SSE in the body, and its slot is free again.
 */
@TestPropertySource(properties = {"app.workers.enabled=false", "app.tracking.emitter-timeout=1s"})
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
class TrackTimeoutIT extends TrackITBase {

    @Test
    void aTimedOutStreamEndsCleanlyAndFreesItsSlot() {
        UUID order = heldOrder(insertRider(2), "READY");
        try (SseClient sse = openLive(order)) {
            assertThat(sse.awaitEnd(WAIT)).as("the server ends the stream").isTrue();
            assertThat(sse.foreignLines()).as("the 503 JSON envelope must not be written into an open SSE stream")
                    .isEmpty();
        }
        await().atMost(WAIT).untilAsserted(() -> assertThat(hub.trackedOrders()).isZero());
    }
}
