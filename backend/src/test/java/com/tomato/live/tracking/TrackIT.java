package com.tomato.live.tracking;

import static org.assertj.core.api.Assertions.assertThat;

import com.tomato.live.common.security.Role;
import com.tomato.live.riders.repository.LocationStore;
import com.tomato.live.testsupport.IntegrationTestBase;
import com.tomato.live.testsupport.SseClient;
import java.time.Duration;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import tools.jackson.databind.JsonNode;

/**
 * Step 6 end to end: real HTTP, real Redis Pub/Sub, real SSE.
 * Fixture: restaurant at (12.97, 77.59), dropoff (12.98, 77.60) (see {@code IntegrationTestBase.insertOrder}).
 */
class TrackIT extends IntegrationTestBase {

    private static final Duration WAIT = Duration.ofSeconds(5);

    @Autowired
    private LocationStore locations;

    private record Fixture(UUID customer, UUID restaurant, UUID rider, UUID order) {
    }

    /** An order in {@code status} with {@code rider} assigned (ACCEPTED offer, active_load 1, rider:{id}:orders). */
    private Fixture assigned(String status) {
        UUID customer = insertUser(Role.CUSTOMER);
        UUID restaurant = insertRestaurant();
        UUID rider = insertRider(2);
        UUID order = insertOrder(customer, restaurant, rider, status, "track-" + UUID.randomUUID());
        insertOffer(order, rider, "ACCEPTED");
        jdbc.sql("UPDATE riders SET active_load = 1 WHERE id = :id").param("id", rider).update();
        locations.addActiveOrder(rider, order);
        return new Fixture(customer, restaurant, rider, order);
    }

    private static String track(UUID order) {
        return "/api/orders/" + order + "/track";
    }

    private SseClient open(UUID order, UUID user, Role role) {
        return SseClient.open(port, track(order) + "?access_token=" + tokenFor(user, role));
    }

    private JsonNode data(SseClient.Event e) {
        return jsonMapper.readTree(e.data());
    }

    private void ping(UUID rider, double lat, double lng) {
        ApiResponse res = post("/api/riders/" + rider + "/location", tokenFor(rider, Role.RIDER),
                "{\"lat\":" + lat + ",\"lng\":" + lng + ",\"speed\":6}");
        assertThat(res.status()).isEqualTo(202);
    }

    // ------------------------------------------------------------------ access

    @Test
    void withoutATokenIs401() {
        Fixture f = assigned("READY");
        assertErrorEnvelope(get(track(f.order()), null), 401, "UNAUTHENTICATED");
    }

    @Test
    void anotherCustomerIs403AndAnUnknownOrderIs404() {
        Fixture f = assigned("READY");
        assertErrorEnvelope(get(track(f.order()), tokenFor(insertUser(Role.CUSTOMER), Role.CUSTOMER)), 403,
                "FORBIDDEN");
        assertErrorEnvelope(get(track(UUID.randomUUID()), adminToken()), 404, "NOT_FOUND");
    }

    @Test
    void anSseClientGetsTheJsonErrorEnvelopeToo() {
        Fixture f = assigned("READY");
        try (SseClient sse = open(f.order(), insertUser(Role.CUSTOMER), Role.CUSTOMER)) {
            assertThat(sse.status()).isEqualTo(403);
            assertThat(sse.contentType()).startsWith("application/json");
        }
    }

    @Test
    void theRestaurantAndTheAssignedRiderMayWatchToo() {
        Fixture f = assigned("READY");
        try (SseClient byRestaurant = open(f.order(), f.restaurant(), Role.RESTAURANT);
             SseClient byRider = open(f.order(), f.rider(), Role.RIDER)) {
            assertThat(byRestaurant.status()).isEqualTo(200);
            assertThat(byRider.status()).isEqualTo(200);
            assertThat(byRestaurant.await("snapshot", WAIT)).isNotNull();
            assertThat(byRider.await("snapshot", WAIT)).isNotNull();
        }
    }

    // ------------------------------------------------------------------ events

    @Test
    void snapshotFirstThenLocationAndEtaOnEveryPing() {
        Fixture f = assigned("READY");
        try (SseClient sse = open(f.order(), f.customer(), Role.CUSTOMER)) {
            assertThat(sse.status()).isEqualTo(200);
            assertThat(sse.contentType()).startsWith("text/event-stream");

            JsonNode snapshot = data(sse.await("snapshot", WAIT));
            assertThat(sse.seen().getFirst().name()).isEqualTo("snapshot");
            assertThat(snapshot.path("order_id").asString()).isEqualTo(f.order().toString());
            assertThat(snapshot.path("status").asString()).isEqualTo("READY");
            assertThat(snapshot.path("rider_id").asString()).isEqualTo(f.rider().toString());
            assertThat(snapshot.path("pickup").path("lat").asDouble()).isEqualTo(12.97);
            assertThat(snapshot.path("dropoff").path("lat").asDouble()).isEqualTo(12.98);

            ping(f.rider(), 12.975, 77.595);

            JsonNode location = data(sse.await("location", WAIT));
            assertThat(location.path("rider_id").asString()).isEqualTo(f.rider().toString());
            assertThat(location.path("lat").asDouble()).isEqualTo(12.975);
            assertThat(location.path("lng").asDouble()).isEqualTo(77.595);

            JsonNode eta = data(sse.await("eta", WAIT));
            assertThat(eta.path("phase").asString()).isEqualTo("TO_PICKUP");
            assertThat(eta.path("eta_seconds").asLong()).isGreaterThan(120); // handover alone is 120 s
        }
    }

    @Test
    void aReconnectingClientSeesTheLastPositionInTheSnapshot() {
        Fixture f = assigned("PICKED_UP");
        ping(f.rider(), 12.976, 77.596);
        try (SseClient sse = open(f.order(), f.customer(), Role.CUSTOMER)) {
            JsonNode snapshot = data(sse.await("snapshot", WAIT));
            assertThat(snapshot.path("rider").path("lat").asDouble()).isEqualTo(12.976);
            assertThat(snapshot.path("eta_phase").asString()).isEqualTo("TO_DROPOFF");
            assertThat(snapshot.path("eta_seconds").asLong()).isPositive();
        }
    }

    @Test
    void statusChangesAreStreamedAndTheStreamEndsOnDelivery() {
        Fixture f = assigned("READY");
        String riderToken = tokenFor(f.rider(), Role.RIDER);
        try (SseClient sse = open(f.order(), f.customer(), Role.CUSTOMER)) {
            sse.await("snapshot", WAIT);

            assertThat(post("/api/orders/" + f.order() + "/status", riderToken, "{\"status\":\"PICKED_UP\"}")
                    .status()).isEqualTo(200);
            JsonNode pickedUp = data(sse.await("status", WAIT));
            assertThat(pickedUp.path("status").asString()).isEqualTo("PICKED_UP");
            assertThat(pickedUp.path("from").asString()).isEqualTo("READY");

            assertThat(post("/api/orders/" + f.order() + "/status", riderToken, "{\"status\":\"DELIVERED\"}")
                    .status()).isEqualTo(200);
            assertThat(data(sse.await("status", WAIT)).path("status").asString()).isEqualTo("DELIVERED");
            assertThat(sse.awaitEnd(WAIT)).as("stream closed after DELIVERED").isTrue();
        }
    }

    @Test
    void theCustomerSeesTheRiderBeingAssigned() {
        UUID customer = insertUser(Role.CUSTOMER);
        UUID restaurant = insertRestaurant();
        UUID rider = insertRider(2);
        UUID order = insertOrder(customer, restaurant, null, "READY", "track-" + UUID.randomUUID());
        UUID offer = insertOffer(order, rider, "PENDING");
        jdbc.sql("UPDATE riders SET pending_offers = 1 WHERE id = :id").param("id", rider).update();

        try (SseClient sse = open(order, customer, Role.CUSTOMER)) {
            assertThat(data(sse.await("snapshot", WAIT)).path("rider_id").isNull()).isTrue();

            ApiResponse accepted = post("/api/riders/" + rider + "/offers/" + offer + "/accept",
                    tokenFor(rider, Role.RIDER), "{}");
            assertThat(accepted.status()).isEqualTo(200);

            assertThat(data(sse.await("assigned", WAIT)).path("rider_id").asString()).isEqualTo(rider.toString());
        }
    }

    @Test
    void aFinishedOrderGetsItsSnapshotAndTheStreamCloses() {
        Fixture f = assigned("DELIVERED");
        try (SseClient sse = open(f.order(), f.customer(), Role.CUSTOMER)) {
            assertThat(data(sse.await("snapshot", WAIT)).path("status").asString()).isEqualTo("DELIVERED");
            assertThat(sse.awaitEnd(WAIT)).isTrue();
        }
    }
}
