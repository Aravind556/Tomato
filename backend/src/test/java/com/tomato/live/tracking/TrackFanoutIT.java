package com.tomato.live.tracking;

import static org.assertj.core.api.Assertions.assertThat;

import com.tomato.live.common.config.RedisKeys;
import com.tomato.live.common.security.Role;
import com.tomato.live.orders.entity.OrderStatus;
import com.tomato.live.orders.service.OrderStatusChanged;
import com.tomato.live.testsupport.SseClient;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.JsonNode;

/**
 * Step 6 fan-out rules end to end (D21): which pings and changes reach which streams, and who may open one. "Nothing
 * was sent" is asserted with a sentinel: a later event that must arrive, then everything seen so far is checked.
 */
class TrackFanoutIT extends TrackITBase {

    @Autowired
    private ApplicationEventPublisher events;

    @Autowired
    private TransactionTemplate tx;

    @BeforeEach
    void redisIsUp() {
        awaitBreakerClosed();
    }

    private static boolean absent(JsonNode node) {
        return node.isMissingNode() || node.isNull();
    }

    private List<Double> latitudes(SseClient sse) {
        return sse.seen().stream().filter(e -> e.name().equals("location"))
                .map(e -> data(e).path("lat").asDouble()).toList();
    }

    // ------------------------------------------------------------------ pings

    @Test
    void anOutOfOrderPingIsNotPublished() {
        UUID rider = insertRider(2);
        UUID order = heldOrder(rider, "PICKED_UP");
        long ts = redisNowMs() - 60_000;
        try (SseClient sse = openLive(order)) {
            assertThat(ping(rider, 12.971, 77.59, ts).body().get("stored").asBoolean()).isTrue();
            assertThat(data(sse.await("location", WAIT)).path("ts").asLong()).isEqualTo(ts);

            ApiResponse older = ping(rider, 12.972, 77.59, ts - 5_000);
            ApiResponse sameTs = ping(rider, 12.973, 77.59, ts);
            assertThat(older.status()).isEqualTo(202);
            assertThat(older.body().get("stored").asBoolean()).isFalse();
            assertThat(sameTs.body().get("stored").asBoolean()).isFalse();

            assertThat(ping(rider, 12.974, 77.59, ts + 5_000).status()).isEqualTo(202); // sentinel
            assertThat(data(sse.await("location", WAIT)).path("lat").asDouble()).isEqualTo(12.974);
            assertThat(latitudes(sse)).containsExactly(12.971, 12.974);
        }
    }

    @Test
    void onePingReachesTheStreamsOfAllTheRidersOrdersAndNoOthers() {
        UUID rider = insertRider(2);
        UUID otherRider = insertRider(2);
        UUID first = heldOrder(rider, "PICKED_UP");
        UUID second = heldOrder(rider, "READY");
        UUID foreign = heldOrder(otherRider, "PICKED_UP");
        try (SseClient a = openLive(first); SseClient b = openLive(second); SseClient c = openLive(foreign)) {
            assertThat(ping(rider, 12.975, 77.595).status()).isEqualTo(202);

            JsonNode onFirst = data(a.await("location", WAIT));
            JsonNode onSecond = data(b.await("location", WAIT));
            assertThat(onFirst.path("order_id").asString()).isEqualTo(first.toString());
            assertThat(onSecond.path("order_id").asString()).isEqualTo(second.toString());
            assertThat(List.of(onFirst, onSecond)).allSatisfy(l -> {
                assertThat(l.path("rider_id").asString()).isEqualTo(rider.toString());
                assertThat(l.path("lat").asDouble()).isEqualTo(12.975);
            });
            assertThat(data(a.await("eta", WAIT)).path("phase").asString()).isEqualTo("TO_DROPOFF");
            assertThat(data(b.await("eta", WAIT)).path("phase").asString()).isEqualTo("TO_PICKUP");

            assertThat(ping(otherRider, 12.976, 77.596).status()).isEqualTo(202); // sentinel
            c.await("location", WAIT);
            assertThat(latitudes(c)).containsExactly(12.976);
        }
    }

    @Test
    void headingIsOptionalAndForwardedWhenSent() {
        UUID rider = insertRider(2);
        UUID order = heldOrder(rider, "PICKED_UP");
        try (SseClient sse = openLive(order)) {
            assertThat(ping(rider, 12.975, 77.595).status()).isEqualTo(202); // neither heading nor speed
            JsonNode without = data(sse.await("location", WAIT));
            assertThat(without.path("lat").asDouble()).isEqualTo(12.975);
            assertThat(absent(without.path("heading"))).as("heading in %s", without).isTrue();
            assertThat(without.path("ts").asLong()).isPositive();
            assertThat(data(sse.await("eta", WAIT)).path("eta_seconds").asLong()).as("default speed").isPositive();

            assertThat(ping(rider, "{\"lat\":12.976,\"lng\":77.596,\"heading\":90,\"ts\":" + (redisNowMs() + 1_000)
                    + "}").status()).isEqualTo(202);
            assertThat(data(sse.await("location", WAIT)).path("heading").asDouble()).isEqualTo(90.0);
        }
    }

    /** Accept must add the order to the rider's active set, or the customer sees `assigned` but never a position. */
    @Test
    void afterTheAcceptTheRidersPingsReachTheStream() {
        UUID rider = insertRider(2);
        UUID order = insertOrder(insertUser(Role.CUSTOMER), insertRestaurant(), null, "READY",
                "track-" + UUID.randomUUID());
        UUID offer = insertOffer(order, rider, "PENDING");
        jdbc.sql("UPDATE riders SET pending_offers = 1 WHERE id = :id").param("id", rider).update();
        try (SseClient sse = openLive(order)) {
            assertThat(post("/api/riders/" + rider + "/offers/" + offer + "/accept", tokenFor(rider, Role.RIDER),
                    "{}").status()).isEqualTo(200);
            sse.await("assigned", WAIT);

            assertThat(ping(rider, 12.975, 77.595).status()).isEqualTo(202);

            assertThat(data(sse.await("location", WAIT)).path("rider_id").asString()).isEqualTo(rider.toString());
            assertThat(data(sse.await("eta", WAIT)).path("phase").asString()).isEqualTo("TO_PICKUP");
        }
    }

    // ------------------------------------------------------------------ status

    @Test
    void cancellationIsStreamedToEveryViewerThenTheStreamsEnd() {
        UUID order = heldOrder(insertRider(2), "READY");
        try (SseClient a = openLive(order); SseClient b = openLive(order)) {
            assertThat(changeStatus(order, adminToken(), "CANCELLED").status()).isEqualTo(200);

            for (SseClient sse : List.of(a, b)) {
                JsonNode status = data(sse.await("status", WAIT));
                assertThat(status.path("from").asString()).isEqualTo("READY");
                assertThat(status.path("status").asString()).isEqualTo("CANCELLED");
                assertThat(sse.awaitEnd(WAIT)).as("stream closed after CANCELLED").isTrue();
                assertThat(sse.foreignLines()).isEmpty();
            }
        }
    }

    /** AFTER_COMMIT: a change that was rolled back is never shown to the customer. */
    @Test
    void aRolledBackStatusChangeIsNotStreamed() {
        UUID order = heldOrder(insertRider(2), "READY");
        try (SseClient sse = openLive(order)) {
            tx.executeWithoutResult(status -> {
                events.publishEvent(new OrderStatusChanged(order, OrderStatus.READY, OrderStatus.CANCELLED));
                status.setRollbackOnly();
            });
            tx.executeWithoutResult(status -> // sentinel
                    events.publishEvent(new OrderStatusChanged(order, OrderStatus.READY, OrderStatus.PICKED_UP)));

            assertThat(data(sse.await("status", WAIT)).path("status").asString()).isEqualTo("PICKED_UP");
        }
    }

    // ------------------------------------------------------------------ Pub/Sub

    /** Another app instance is just another publisher on {@code order:{id}}; junk there must not stop the listener. */
    @Test
    void messagesOfAnotherInstanceArriveAndUnreadableOnesAreSkipped() {
        UUID rider = insertRider(2);
        UUID order = heldOrder(rider, "READY");
        String channel = RedisKeys.orderChannel(order);
        try (SseClient sse = openLive(order)) {
            redis.convertAndSend(channel, "not json");
            redis.convertAndSend(channel, "{\"type\":\"status\",\"order_id\":\"not-a-uuid\"}");
            redis.convertAndSend(channel, "{\"type\":\"surge\",\"order_id\":\"" + order + "\"}");
            redis.convertAndSend(channel, "{\"type\":\"assigned\",\"order_id\":\"" + order + "\",\"rider_id\":\""
                    + rider + "\",\"added_later\":1}");

            assertThat(data(sse.await("assigned", WAIT)).path("rider_id").asString()).isEqualTo(rider.toString());
            assertThat(sse.seen()).extracting(SseClient.Event::name).containsExactly("snapshot", "assigned");
        }
    }

    // ------------------------------------------------------------------ access

    @Test
    void ridersAndRestaurantsOfOtherOrdersAreForbidden() {
        UUID order = heldOrder(insertRider(2), "READY");
        assertErrorEnvelope(get(track(order), tokenFor(insertRider(2), Role.RIDER)), 403, "FORBIDDEN");
        assertErrorEnvelope(get(track(order), tokenFor(insertRestaurant(), Role.RESTAURANT)), 403, "FORBIDDEN");
    }

    @Test
    void aBadTokenIs401AndABadOrderIdIs400() {
        UUID order = heldOrder(insertRider(2), "READY");
        assertErrorEnvelope(get(track(order) + "?access_token=garbage", null), 401, "UNAUTHENTICATED");
        assertErrorEnvelope(get("/api/orders/not-a-uuid/track", adminToken()), 400, "VALIDATION_FAILED");
    }

    @Test
    void theAuthorizationHeaderWorksTooAndAdminsMayWatch() {
        UUID order = insertOrder(insertUser(Role.CUSTOMER), insertRestaurant(), null, "CANCELLED",
                "track-" + UUID.randomUUID()); // finished: the response ends, so a plain GET returns
        ApiResponse res = get(track(order), adminToken());
        assertThat(res.status()).isEqualTo(200);
        assertThat(res.raw()).contains("event:snapshot").contains("\"status\":\"CANCELLED\"");
    }
}
