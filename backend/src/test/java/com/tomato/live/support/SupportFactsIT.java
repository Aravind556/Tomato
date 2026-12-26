package com.tomato.live.support;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import com.tomato.live.common.config.RedisKeys;
import com.tomato.live.common.redis.RedisCircuitBreaker;
import com.tomato.live.common.redis.RedisUnavailableException;
import com.tomato.live.orders.OrdersITBase;
import com.tomato.live.riders.repository.LocationStore;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.redis.RedisConnectionFailureException;
import org.springframework.data.redis.connection.stream.RecordId;
import org.springframework.data.redis.connection.stream.StreamRecords;
import tools.jackson.databind.JsonNode;

/**
 * What support reads from a real order, in every status, with no LLM configured (the shared context has no key): the
 * template answer, the rider's position and ETA, and the delay reasons built from real event rows.
 */
class SupportFactsIT extends OrdersITBase {

    @Autowired
    private RedisCircuitBreaker breaker;

    @Autowired
    private LocationStore store;

    private void awaitBreakerClosed() {
        await().atMost(Duration.ofSeconds(30)).pollInterval(Duration.ofMillis(200)).until(() -> {
            try {
                store.redisNowMillis(); // may be the probe that closes it
            } catch (RedisUnavailableException stillOpen) {
                return false;
            }
            return breaker.state() == RedisCircuitBreaker.State.CLOSED;
        });
    }

    /** Asks as the customer and checks everything that must hold for any answer without an LLM. */
    private JsonNode ask(Actors a, UUID order, String question, String status) {
        ApiResponse res = post("/api/support/ask", a.customerToken(),
                json(Map.of("order_id", order, "question", question)));
        assertThat(res.status()).as(res.raw()).isEqualTo(200);
        assertThat(res.body().get("answered_by").asString()).isEqualTo("TEMPLATE");
        assertThat(res.body().get("grounding").get("status").asString()).isEqualTo(status).isEqualTo(dbStatus(order));
        assertThat(res.body().get("answer").asString()).contains(status);
        assertThat(names(res.body().get("grounding"))).containsExactlyInAnyOrder("status", "eta_seconds",
                "rider_distance_m", "late", "minutes_late", "delay_reasons");
        return res.body();
    }

    private static List<String> strings(JsonNode array) {
        return array.valueStream().map(JsonNode::asString).toList();
    }

    private UUID acceptedOrder(Actors a) {
        UUID order = placeOrder(a);
        markPaid(order);
        assertThat(setStatus(order, a.restaurantToken(), "ACCEPTED").status()).isEqualTo(200);
        return order;
    }

    private UUID readyOrder(Actors a) {
        UUID order = acceptedOrder(a);
        assertThat(setStatus(order, a.restaurantToken(), "READY").status()).isEqualTo(200);
        return order;
    }

    /** As accepting an offer would leave it. */
    private void assign(UUID order, UUID rider) {
        assignRider(order, rider);
        jdbc.sql("UPDATE riders SET active_load = active_load + 1 WHERE id = :id").param("id", rider).update();
    }

    private void ping(Actors a, double lat, double lng) {
        ApiResponse res = post("/api/riders/" + a.rider() + "/location", a.riderToken(),
                "{\"lat\":" + lat + ",\"lng\":" + lng + "}");
        assertThat(res.status()).as(res.raw()).isEqualTo(202);
    }

    private JsonNode delay(UUID order) {
        ApiResponse res = get("/api/orders/" + order + "/delay", adminToken());
        assertThat(res.status()).as(res.raw()).isEqualTo(200);
        return res.body();
    }

    // ---------------------------------------------------------------- answers

    @Test
    void theAnswerFollowsTheOrderFromReadyToDelivered() {
        awaitBreakerClosed();
        Actors a = actors();
        UUID order = readyOrder(a);

        JsonNode noRider = ask(a, order, "Where is my order?", "READY");
        assertThat(noRider.get("answer").asString()).contains("looking for a rider", "promised within")
                .doesNotContain("arrive");
        assertThat(noRider.get("grounding").get("eta_seconds").isNull()).isTrue();
        assertThat(strings(noRider.get("tool_calls")))
                .containsExactly("get_order_status", "get_rider_location_and_eta");

        assign(order, a.rider());
        assertThat(ask(a, order, "Where is my order?", "READY").get("grounding").get("eta_seconds").isNull())
                .as("a rider without a position has no ETA").isTrue();

        ping(a, 12.98, 77.59); // 1.1 km north of the restaurant
        JsonNode toPickup = ask(a, order, "Where is my order?", "READY");
        assertThat(toPickup.get("answer").asString()).contains("rider is assigned").doesNotContain("looking for");
        assertRealEta(a, order, toPickup);
        assertThat(toPickup.get("grounding").get("rider_distance_m").asLong()).isBetween(1_100L, 1_125L);

        assertThat(setStatus(order, a.riderToken(), "PICKED_UP").status()).isEqualTo(200);
        JsonNode toDropoff = ask(a, order, "Where is my order?", "PICKED_UP");
        assertThat(toDropoff.get("answer").asString()).contains("on the way to you");
        assertRealEta(a, order, toDropoff);

        assertThat(setStatus(order, a.riderToken(), "DELIVERED").status()).isEqualTo(200);
        JsonNode done = ask(a, order, "Where is my order?", "DELIVERED");
        assertThat(done.get("answer").asString()).isEqualTo("Your order was DELIVERED.");
        assertThat(done.get("grounding").get("eta_seconds").isNull()).isTrue();
        assertThat(done.get("grounding").get("rider_distance_m").isNull()).isTrue();
    }

    /** The ETA is the one of the order JSON, and the sentence says it in minutes, rounded up. */
    private void assertRealEta(Actors a, UUID order, JsonNode answer) {
        long eta = answer.get("grounding").get("eta_seconds").asLong();
        assertThat(eta).isPositive()
                .isEqualTo(get("/api/orders/" + order, a.customerToken()).body().get("eta_seconds").asLong());
        assertThat(answer.get("answer").asString()).contains("arrive in about " + (eta + 59) / 60 + " min.");
    }

    @Test
    void aCancelledOrderIsNeitherLateNorStillComing() {
        Actors a = actors();
        UUID order = placeOrder(a);
        assertThat(setStatus(order, a.customerToken(), "CANCELLED").status()).isEqualTo(200);
        jdbc.sql("UPDATE orders SET promised_at = now() - interval '1 hour' WHERE id = :id").param("id", order)
                .update();

        JsonNode body = ask(a, order, "Why is it late?", "CANCELLED");
        assertThat(body.get("answer").asString()).startsWith("Your order was CANCELLED.")
                .doesNotContain("arrive", "min late", "promised");
        assertThat(body.get("grounding").get("late").asBoolean()).isFalse();
        assertThat(strings(body.get("tool_calls"))).contains("get_delay_analysis");
    }

    @Test
    void redisDownOnlyCostsTheEta() {
        awaitBreakerClosed();
        Actors a = actors();
        UUID order = readyOrder(a);
        assign(order, a.rider());
        assertThat(setStatus(order, a.riderToken(), "PICKED_UP").status()).isEqualTo(200);
        ping(a, 12.98, 77.59);
        assertThat(ask(a, order, "Where is it?", "PICKED_UP").get("grounding").get("eta_seconds").isNull()).isFalse();

        try {
            // Opens the breaker without touching the shared container; it then sheds every Redis call for 5 s
            for (int i = 0; i < 100 && breaker.state() != RedisCircuitBreaker.State.OPEN; i++) {
                try {
                    breaker.run("test", () -> {
                        throw new RedisConnectionFailureException("simulated outage");
                    });
                } catch (RedisUnavailableException expected) {
                    // counted by the breaker
                }
            }
            assertThat(breaker.state()).isEqualTo(RedisCircuitBreaker.State.OPEN);

            JsonNode body = ask(a, order, "Where is it?", "PICKED_UP");
            assertThat(body.get("grounding").get("eta_seconds").isNull()).isTrue();
            assertThat(body.get("answer").asString()).contains("on the way to you").doesNotContain("arrive");
        } finally {
            awaitBreakerClosed();
        }
    }

    @Test
    void invalidQuestionsAreRefusedAndAliasesAccepted() {
        Actors a = actors();
        UUID order = placeOrder(a);
        String id = "\"order_id\":\"" + order + "\"";
        Stream.of("{" + id + "}", "{\"question\":\"Where?\"}", "{\"order_id\":\"42\",\"question\":\"Where?\"}", "{}",
                        "{" + id + ",\"question\":\"" + "x".repeat(501) + "\"}")
                .forEach(body -> assertErrorEnvelope(post("/api/support/ask", a.customerToken(), body), 400,
                        "VALIDATION_FAILED"));
        assertThat(post("/api/support/ask", a.customerToken(),
                "{" + id + ",\"question\":\"" + "x".repeat(500) + "\"}").status()).isEqualTo(200);
        assertThat(post("/api/support/ask", a.customerToken(),
                "{\"orderId\":\"" + order + "\",\"message\":\"Where?\",\"extra\":1}").status()).isEqualTo(200);
    }

    // ---------------------------------------------------------------- delay reasons from real rows

    private void event(UUID order, String type, Map<String, Object> payload) {
        jdbc.sql("INSERT INTO order_events (order_id, type, payload) VALUES (:id, :type, CAST(:payload AS jsonb))")
                .param("id", order).param("type", type).param("payload", json(payload)).update();
    }

    @Test
    void dispatchRiderDemandAndDistanceReasonsComeFromTheLog() {
        Actors a = actors();
        UUID order = readyOrder(a);
        // READY 10 min ago, two unanswered offers and a round without riders, then a far rider that went silent
        jdbc.sql("UPDATE order_events SET at = at - interval '12 minutes' WHERE order_id = :id").param("id", order)
                .update();
        jdbc.sql("UPDATE order_events SET at = at + interval '2 minutes' WHERE order_id = :id AND to_status = 'READY'")
                .param("id", order).update();
        jdbc.sql("UPDATE orders SET created_at = created_at - interval '12 minutes', surge_multiplier = 1.25, "
                + "dropoff_lat = 13.03 WHERE id = :id").param("id", order).update(); // 6.7 km or a little more
        event(order, "DISPATCH_RETRY_SCHEDULED", Map.of("reason", "NO_RIDER_IN_RADIUS"));
        event(order, "OFFER_EXPIRED", Map.of("rider_id", UUID.randomUUID()));
        event(order, "OFFER_EXPIRED", Map.of("rider_id", UUID.randomUUID()));
        event(order, "OFFER_CREATED", Map.of("rider_id", a.rider(), "distance_m", 3_500));
        event(order, "OFFER_CREATED", Map.of("rider_id", UUID.randomUUID(), "distance_m", 9_000));
        assign(order, a.rider());
        event(order, "RIDER_WENT_OFFLINE", Map.of("rider_id", a.rider()));

        JsonNode body = delay(order);

        assertThat(body.get("reasons").valueStream().map(r -> r.get("code").asString())).containsExactly(
                "NO_RIDER_AVAILABLE", "OFFER_TIMEOUTS", "RIDER_FAR_FROM_PICKUP", "RIDER_OFFLINE", "HIGH_DEMAND_SURGE",
                "LONG_DISTANCE");
        assertThat(body.get("reasons").get(0).get("minutes").asLong()).isBetween(9L, 11L);
        assertThat(body.get("reasons").get(2).get("detail").asString()).as("the assigned rider's offer")
                .contains("3.5 km");
    }

    @Test
    void aRiderThatStandsStillFarFromTheCustomerIsStalled() {
        awaitBreakerClosed();
        Actors a = actors();
        UUID order = readyOrder(a);
        assign(order, a.rider());
        assertThat(setStatus(order, a.riderToken(), "PICKED_UP").status()).isEqualTo(200);
        ping(a, 12.97, 77.59); // at the restaurant, at least 1 km from the customer
        assertThat(delay(order).get("primary_reason").isNull()).as("not watched long enough").isTrue();

        long now = store.redisNowMillis();
        String key = RedisKeys.orderTrail(order);
        for (int s = 210; s >= 0; s -= 30) {
            redis.opsForStream().add(StreamRecords.string(Map.of("lat", "12.97", "lng", "77.59")).withStreamKey(key)
                    .withId(RecordId.of(now - s * 1000L, 0)));
        }
        try {
            assertThat(delay(order).get("primary_reason").asString()).isEqualTo("RIDER_STALLED");
        } finally {
            redis.delete(key);
        }
    }

    // ---------------------------------------------------------------- ops list

    private JsonNode listed(UUID order) {
        ApiResponse all = get("/api/admin/delays", adminToken());
        assertThat(all.status()).as(all.raw()).isEqualTo(200);
        assertThat(all.body().get("late_orders").asInt() + all.body().get("at_risk_orders").asInt())
                .isEqualTo(all.body().get("orders").size());
        return all.body().get("orders").valueStream()
                .filter(o -> o.get("order_id").asString().equals(order.toString())).findFirst().orElse(null);
    }

    @Test
    void theOpsListHasLateOrdersButNoHealthyAndNoFinishedOnes() {
        Actors a = actors();
        UUID healthy = acceptedOrder(a);
        UUID late = acceptedOrder(a);
        // the earliest promise comes first, so leftovers of other tests cannot push it out of the list
        jdbc.sql("UPDATE orders SET promised_at = now() - interval '3650 days' WHERE id = :id").param("id", late)
                .update();

        assertThat(listed(late)).isNotNull();
        assertThat(listed(late).get("late").asBoolean()).isTrue();
        assertThat(listed(healthy)).isNull();
        assertThat(delay(healthy).get("late").asBoolean()).isFalse();
        assertThat(delay(healthy).get("reasons").isEmpty()).isTrue();

        // a customer who is still paying is not a delay, until it takes too long
        UUID unpaid = placeOrder(a);
        jdbc.sql("UPDATE orders SET promised_at = now() + interval '1 minute' WHERE id = :id").param("id", unpaid)
                .update();
        assertThat(listed(unpaid)).isNull();
        jdbc.sql("UPDATE orders SET created_at = created_at - interval '6 minutes' WHERE id = :id")
                .param("id", unpaid).update();
        assertThat(listed(unpaid).get("primary_reason").asString()).isEqualTo("PAYMENT_PENDING");
        jdbc.sql("UPDATE orders SET promised_at = now() - interval '1 minute' WHERE id = :id").param("id", unpaid)
                .update();
        assertThat(listed(unpaid)).as("abandoned, it must not push live orders out of the list").isNull();

        assertThat(setStatus(late, adminToken(), "CANCELLED").status()).isEqualTo(200);
        assertThat(listed(late)).as("finished").isNull();
    }
}
