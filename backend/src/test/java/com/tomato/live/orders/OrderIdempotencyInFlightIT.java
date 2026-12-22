package com.tomato.live.orders;

import static org.assertj.core.api.Assertions.assertThat;

import java.sql.Connection;
import java.sql.Statement;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Collectors;
import org.junit.jupiter.api.Test;

/**
 * Idempotent create while the first request is still in flight, made deterministic: a test transaction
 * holds {@code LOCK TABLE order_events IN EXCLUSIVE MODE}, so the first request inserts its order row
 * (uncommitted) and then blocks on its ORDER_PLACED event. A second same-key request is then sent and
 * observed (pg_stat_activity) blocking on the first one's unique-index entry. Only then is the lock released.
 * Plus a mixed-body parallel race.
 */
class OrderIdempotencyInFlightIT extends OrdersITBase {

    private static final String ORDER_INSERT = "INSERT INTO orders (";
    private static final String EVENT_INSERT = "INSERT INTO order_events (";

    private String body(Actors a) {
        return "{\"restaurant_id\":\"" + a.restaurant() + "\",\"items\":[{\"name\":\"Thali\",\"qty\":2,\"price\":150}]}";
    }

    @Test
    void aSameKeyRequestArrivingWhileTheFirstIsUncommittedWaitsThenReplaysTheSameOrder() throws Exception {
        Actors a = actors();
        String key = "inflight-" + UUID.randomUUID();
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try (Connection lock = lockConnection(); Statement st = lock.createStatement()) {
            st.execute("LOCK TABLE order_events IN EXCLUSIVE MODE");

            Future<ApiResponse> first = pool.submit(() -> createOrder(a.customerToken(), key, body(a)));
            awaitBlocked(EVENT_INSERT, 1, first);          // order row inserted, not committed
            Future<ApiResponse> second = pool.submit(() -> createOrder(a.customerToken(), key, body(a)));
            awaitBlocked(ORDER_INSERT, 1, first, second);  // waits on the first's unique-index entry

            assertThat(orderCount(a.customer())).as("nothing is committed while both are in flight").isZero();
            lock.rollback();                                // release the table lock

            ApiResponse r1 = first.get(30, TimeUnit.SECONDS);
            ApiResponse r2 = second.get(30, TimeUnit.SECONDS);
            assertThat(r1.status()).as(r1.raw()).isEqualTo(201);
            assertThat(r1.headers().getFirst("Idempotent-Replayed")).isNull();
            assertThat(r2.status()).as(r2.raw()).isEqualTo(200);
            assertThat(r2.headers().getFirst("Idempotent-Replayed")).isEqualTo("true");
            assertThat(r2.body().get("id")).isEqualTo(r1.body().get("id"));
            assertThat(r2.body().get("total")).isEqualTo(r1.body().get("total"));

            UUID id = UUID.fromString(r1.body().get("id").asString());
            assertThat(orderCount(a.customer())).isEqualTo(1);
            assertThat(eventCount(id, "ORDER_PLACED")).isEqualTo(1);
            assertThat(eventCount(id, "ORDER_CREATE_REPLAYED")).isEqualTo(1);
            assertThat(r2.body().get("timeline")).extracting(e -> e.get("type").asString())
                    .containsExactly("ORDER_PLACED", "ORDER_CREATE_REPLAYED");
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void whenTheInFlightFirstRequestFailsTheWaitingRetryCreatesTheOrderInsteadOfErroring() throws Exception {
        Actors a = actors();
        String key = "inflight-fail-" + UUID.randomUUID();
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try (Connection lock = lockConnection(); Statement st = lock.createStatement()) {
            st.execute("LOCK TABLE order_events IN EXCLUSIVE MODE");

            Future<ApiResponse> first = pool.submit(() -> createOrder(a.customerToken(), key, body(a)));
            awaitBlocked(EVENT_INSERT, 1, first);
            int firstPid = blockedOn(EVENT_INSERT).getFirst();
            Future<ApiResponse> second = pool.submit(() -> createOrder(a.customerToken(), key, body(a)));
            awaitBlocked(ORDER_INSERT, 1, first, second);

            // the first request dies mid-transaction (e.g. a crash): its order row is rolled back
            assertThat(jdbc.sql("SELECT pg_cancel_backend(:pid)").param("pid", firstPid)
                    .query(Boolean.class).single()).isTrue();
            ApiResponse r1 = first.get(30, TimeUnit.SECONDS);
            assertErrorEnvelope(r1, 500, "INTERNAL_ERROR");

            // the waiting request now owns the key: its own order row is in, blocked on its own event
            awaitBlocked(EVENT_INSERT, 1, second);
            lock.rollback();

            ApiResponse r2 = second.get(30, TimeUnit.SECONDS);
            assertThat(r2.status()).as(r2.raw()).isEqualTo(201);
            assertThat(r2.headers().getFirst("Idempotent-Replayed")).isNull();
            UUID id = UUID.fromString(r2.body().get("id").asString());
            assertThat(orderCount(a.customer())).isEqualTo(1);
            assertThat(eventCount(id, "ORDER_PLACED")).isEqualTo(1);
            assertThat(eventCount(id, "ORDER_CREATE_REPLAYED")).isZero();
            assertThat(jdbc.sql("SELECT count(*) FROM order_events e JOIN orders o ON o.id = e.order_id "
                    + "WHERE o.customer_id = :c").param("c", a.customer()).query(Integer.class).single())
                    .as("the failed request left no event behind").isEqualTo(1);
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void parallelSameKeyWithTwoBodiesOneOrderReplaysForTheWinnersBody422ForTheOther() throws Exception {
        Actors a = actors();
        String key = "mixed-" + UUID.randomUUID();
        String bodyA = "{\"restaurant_id\":\"" + a.restaurant() + "\",\"items\":[{\"name\":\"A\",\"qty\":1}]}";
        // same order as bodyA through aliases / field order would replay; bodyB is a genuinely different order
        String bodyB = "{\"restaurant_id\":\"" + a.restaurant() + "\",\"items\":[{\"name\":\"B\",\"qty\":1}]}";
        AtomicInteger n = new AtomicInteger();

        List<ApiResponse> responses = concurrently(20, () -> createOrder(a.customerToken(), key,
                n.getAndIncrement() % 2 == 0 ? bodyA : bodyB));

        assertThat(responses).extracting(ApiResponse::status).allSatisfy(s -> assertThat(s).isIn(200, 201, 422));
        List<ApiResponse> created = responses.stream().filter(r -> r.status() == 201).toList();
        assertThat(created).hasSize(1);
        String winnerItem = created.getFirst().body().get("items").get(0).get("name").asString();
        assertThat(responses.stream().filter(r -> r.status() == 200))
                .hasSize(9)
                .allSatisfy(r -> {
                    assertThat(r.headers().getFirst("Idempotent-Replayed")).isEqualTo("true");
                    assertThat(r.body().get("id")).isEqualTo(created.getFirst().body().get("id"));
                    assertThat(r.body().get("items").get(0).get("name").asString()).isEqualTo(winnerItem);
                });
        assertThat(responses.stream().filter(r -> r.status() == 422)).hasSize(10)
                .allSatisfy(r -> assertErrorEnvelope(r, 422, "IDEMPOTENCY_KEY_REUSED"));
        Set<String> ids = responses.stream().filter(r -> r.status() != 422)
                .map(r -> r.body().get("id").asString()).collect(Collectors.toSet());
        assertThat(ids).hasSize(1);

        UUID id = UUID.fromString(ids.iterator().next());
        assertThat(orderCount(a.customer())).isEqualTo(1);
        assertThat(eventCount(id, "ORDER_PLACED")).isEqualTo(1);
        assertThat(eventCount(id, "ORDER_CREATE_REPLAYED")).as("one per successful replay, none per 422")
                .isEqualTo(9);
    }
}
