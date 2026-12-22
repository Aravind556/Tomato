package com.tomato.live.orders;

import static org.assertj.core.api.Assertions.assertThat;

import com.tomato.live.common.security.Role;
import com.tomato.live.testsupport.IntegrationTestBase;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.springframework.http.HttpMethod;

/** Shared fixtures for the order ITs: actors, create / status calls through HTTP, native test hints. */
public abstract class OrdersITBase extends IntegrationTestBase {

    /** One customer, one restaurant (12.97, 77.59, prep 15 min) and one rider (capacity 2), with tokens. */
    protected record Actors(UUID customer, String customerToken, UUID restaurant, String restaurantToken,
                            UUID rider, String riderToken) {
    }

    protected Actors actors() {
        UUID customer = insertUser(Role.CUSTOMER);
        UUID restaurant = insertRestaurant();
        UUID rider = insertRider(2);
        return new Actors(customer, tokenFor(customer, Role.CUSTOMER), restaurant, tokenFor(restaurant, Role.RESTAURANT),
                rider, tokenFor(rider, Role.RIDER));
    }

    protected ApiResponse createOrder(String token, String idempotencyKey, String body) {
        return request(HttpMethod.POST, "/api/orders", token, body,
                idempotencyKey == null ? Map.of() : Map.of("Idempotency-Key", idempotencyKey));
    }

    /** Places an order through the API (201) and returns its id. */
    protected UUID placeOrder(Actors a) {
        ApiResponse res = createOrder(a.customerToken(), "key-" + UUID.randomUUID(),
                "{\"restaurant_id\":\"" + a.restaurant() + "\"}");
        assertThat(res.status()).as(res.raw()).isEqualTo(201);
        return UUID.fromString(res.body().get("id").asString());
    }

    protected ApiResponse setStatus(UUID orderId, String token, String status) {
        return post("/api/orders/" + orderId + "/status", token, "{\"status\":\"" + status + "\"}");
    }

    protected ApiResponse setStatus(UUID orderId, String token, String status, String reason) {
        return post("/api/orders/" + orderId + "/status", token,
                json(Map.of("status", status, "reason", reason)));
    }

    // ---- native test hints (no API exists for these until steps 3 and 5) ----

    /** Step 3 (payments) does not exist yet: the webhook will set this. */
    protected void markPaid(UUID orderId) {
        assertThat(jdbc.sql("UPDATE orders SET payment_status = 'PAID' WHERE id = :id").param("id", orderId).update())
                .isEqualTo(1);
    }

    /** Step 5 (dispatch) does not exist yet: accepting an offer will set this. */
    protected void assignRider(UUID orderId, UUID riderId) {
        assertThat(jdbc.sql("UPDATE orders SET rider_id = :r, assigned_at = now() WHERE id = :id")
                .param("r", riderId).param("id", orderId).update()).isEqualTo(1);
    }

    /** Forces a status (fixture only; the API path is what the tests exercise). */
    protected void forceStatus(UUID orderId, String status) {
        assertThat(jdbc.sql("UPDATE orders SET status = :s WHERE id = :id")
                .param("s", status).param("id", orderId).update()).isEqualTo(1);
    }

    protected String dbStatus(UUID orderId) {
        return jdbc.sql("SELECT status FROM orders WHERE id = :id").param("id", orderId).query(String.class).single();
    }

    protected int eventCount(UUID orderId, String type) {
        return jdbc.sql("SELECT count(*) FROM order_events WHERE order_id = :id AND type = :t")
                .param("id", orderId).param("t", type).query(Integer.class).single();
    }

    protected int orderCount(UUID customerId) {
        return jdbc.sql("SELECT count(*) FROM orders WHERE customer_id = :c").param("c", customerId)
                .query(Integer.class).single();
    }

    /**
     * A money value from an event payload, whether it is written as a JSON number or as a 2-dp string
     * (payload format is not part of the order contract; only its value is asserted).
     */
    protected static java.math.BigDecimal money(tools.jackson.databind.JsonNode node) {
        assertThat(node).as("money value").isNotNull();
        return new java.math.BigDecimal(node.asString());
    }

    // ---- deterministic in-flight races: hold a table lock in a test transaction, observe who waits ----

    /** A separate connection (not the app pool) with auto-commit off, for holding locks. */
    protected static java.sql.Connection lockConnection() throws java.sql.SQLException {
        java.sql.Connection c = java.sql.DriverManager.getConnection(POSTGRES.getJdbcUrl(), POSTGRES.getUsername(),
                POSTGRES.getPassword());
        c.setAutoCommit(false);
        return c;
    }

    /** Backends currently waiting on a lock while running a statement whose text contains {@code sql}. */
    protected List<Integer> blockedOn(String sql) {
        return jdbc.sql("""
                        SELECT pid FROM pg_stat_activity
                         WHERE pid <> pg_backend_pid() AND datname = current_database()
                           AND wait_event_type = 'Lock' AND position(:sql in query) > 0""")
                .param("sql", sql).query(Integer.class).list();
    }

    /** Waits until exactly {@code count} backends block on {@code sql}; fails fast if a request already finished. */
    protected void awaitBlocked(String sql, int count, Future<?>... mustStillRun) {
        org.awaitility.Awaitility.await().atMost(java.time.Duration.ofSeconds(15))
                .pollInterval(java.time.Duration.ofMillis(20)).until(() -> {
                    for (Future<?> f : mustStillRun) {
                        if (f.isDone()) {
                            throw new AssertionError("request finished before it was observed in flight: " + f.get());
                        }
                    }
                    return blockedOn(sql).size() == count;
                });
    }

    /** Runs {@code n} copies of {@code task} released together by a start gate; returns their results. */
    protected static <T> List<T> concurrently(int n, Callable<T> task) throws Exception {
        ExecutorService pool = Executors.newFixedThreadPool(n);
        try {
            CountDownLatch ready = new CountDownLatch(n);
            CountDownLatch start = new CountDownLatch(1);
            List<Future<T>> futures = new ArrayList<>();
            for (int i = 0; i < n; i++) {
                futures.add(pool.submit(() -> {
                    ready.countDown();
                    start.await();
                    return task.call();
                }));
            }
            assertThat(ready.await(10, TimeUnit.SECONDS)).isTrue();
            start.countDown();
            List<T> results = new ArrayList<>();
            for (Future<T> f : futures) {
                results.add(f.get(30, TimeUnit.SECONDS));
            }
            return results;
        } finally {
            pool.shutdownNow();
        }
    }
}
