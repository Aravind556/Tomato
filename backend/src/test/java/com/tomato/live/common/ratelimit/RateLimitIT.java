package com.tomato.live.common.ratelimit;

import static org.assertj.core.api.Assertions.assertThat;

import com.tomato.live.common.config.RedisKeys;
import com.tomato.live.common.security.Role;
import com.tomato.live.orders.OrdersITBase;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import org.junit.jupiter.api.Test;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.TestPropertySource;

/**
 * Rate limits over HTTP (PRD §3.9). Burst 3 and one token per 100 s, so no token comes back while a test runs; time is
 * moved by shifting the bucket's {@code at}.
 */
@TestPropertySource(properties = {
        "app.rate-limit.enabled=true",
        "app.rate-limit.orders-per-second=0.01", "app.rate-limit.orders-burst=3",
        "app.rate-limit.pings-per-second=0.01", "app.rate-limit.pings-burst=3",
        "app.rate-limit.support-per-minute=1"
})
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
class RateLimitIT extends OrdersITBase {

    private ApiResponse order(Actors a) {
        return createOrder(a.customerToken(), "key-" + UUID.randomUUID(),
                "{\"restaurant_id\":\"" + a.restaurant() + "\"}");
    }

    private ApiResponse ping(UUID rider, double lat) {
        return post("/api/riders/" + rider + "/location", tokenFor(rider, Role.RIDER),
                "{\"lat\":" + lat + ",\"lng\":77.59}");
    }

    private long ordersOf(UUID customer) {
        return jdbc.sql("SELECT count(*) FROM orders WHERE customer_id = :c").param("c", customer)
                .query(Long.class).single();
    }

    private void letSecondsPass(String key, long seconds) {
        redis.opsForHash().increment(key, "at", -seconds * 1000);
    }

    @Test
    void ordersAboveTheBurstAre429UntilATokenIsBack() {
        Actors a = actors();
        for (int left = 2; left >= 0; left--) {
            ApiResponse ok = order(a);
            assertThat(ok.status()).as(ok.raw()).isEqualTo(201);
            assertThat(ok.headers().getFirst("X-RateLimit-Limit")).isEqualTo("3");
            assertThat(ok.headers().getFirst("X-RateLimit-Remaining")).isEqualTo(Integer.toString(left));
        }

        ApiResponse refused = order(a);
        assertErrorEnvelope(refused, 429, "RATE_LIMITED");
        assertThat(Integer.parseInt(refused.headers().getFirst("Retry-After"))).isBetween(1, 100);
        assertThat(refused.headers().getFirst("X-RateLimit-Remaining")).isEqualTo("0");
        assertThat(ordersOf(a.customer())).isEqualTo(3);

        assertThat(order(actors()).status()).as("another customer has its own bucket").isEqualTo(201);

        letSecondsPass(RedisKeys.rateLimit(RedisKeys.RATE_LIMIT_ORDERS, a.customer().toString()), 100);
        assertThat(order(a).status()).as("one token came back").isEqualTo(201);
        assertThat(order(a).status()).as("only one").isEqualTo(429);
    }

    @Test
    void parallelOrdersNeverGetMoreThanTheBurst() throws Exception {
        Actors a = actors();
        int threads = 20;
        CountDownLatch gate = new CountDownLatch(1);
        List<Future<Integer>> results = new ArrayList<>();
        try (ExecutorService pool = Executors.newFixedThreadPool(threads)) {
            for (int i = 0; i < threads; i++) {
                results.add(pool.submit(() -> {
                    gate.await();
                    return order(a).status();
                }));
            }
            gate.countDown();
            List<Integer> statuses = new ArrayList<>();
            for (Future<Integer> f : results) {
                statuses.add(f.get());
            }
            assertThat(statuses).containsOnly(201, 429);
            assertThat(statuses.stream().filter(s -> s == 201)).hasSize(3);
        }
        assertThat(ordersOf(a.customer())).isEqualTo(3);
    }

    @Test
    void readingOrdersIsNotLimited() {
        Actors a = actors();
        UUID id = UUID.fromString(order(a).body().get("id").asString());
        for (int i = 0; i < 10; i++) {
            ApiResponse res = get("/api/orders/" + id, a.customerToken());
            assertThat(res.status()).isEqualTo(200);
            assertThat(res.headers().getFirst("X-RateLimit-Limit")).isNull();
        }
    }

    @Test
    void aRefusedPingChangesNothingAndTheNextAllowedOneIsStored() {
        UUID rider = insertRider(2);
        for (int left = 2; left >= 0; left--) {
            ApiResponse ok = ping(rider, 12.97);
            assertThat(ok.status()).as(ok.raw()).isEqualTo(202);
            assertThat(ok.headers().getFirst("X-RateLimit-Limit")).isEqualTo("3");
            assertThat(ok.headers().getFirst("X-RateLimit-Remaining")).isEqualTo(Integer.toString(left));
        }

        ApiResponse refused = ping(rider, 12.99);
        assertErrorEnvelope(refused, 429, "RATE_LIMITED");
        assertThat(refused.headers().getFirst("Retry-After")).isNotNull();
        assertThat(storedLat(rider)).isEqualTo(12.97);

        letSecondsPass(RedisKeys.rateLimit(RedisKeys.RATE_LIMIT_PINGS, rider.toString()), 100);
        ApiResponse ok = ping(rider, 12.99);
        assertThat(ok.status()).as(ok.raw()).isEqualTo(202);
        assertThat(ok.body().get("stored").asBoolean()).isTrue();
        assertThat(storedLat(rider)).isEqualTo(12.99);
    }

    @Test
    void supportQuestionsHaveTheirOwnLimit() {
        Actors a = actors();
        String body = "{\"order_id\":\"" + order(a).body().get("id").asString() + "\",\"question\":\"Where is it?\"}";
        assertThat(post("/api/support/ask", a.customerToken(), body).status()).isEqualTo(200);
        ApiResponse refused = post("/api/support/ask", a.customerToken(), body);
        assertErrorEnvelope(refused, 429, "RATE_LIMITED");
        assertThat(Integer.parseInt(refused.headers().getFirst("Retry-After"))).isBetween(1, 60);
        assertThat(order(a).status()).as("orders are not affected").isEqualTo(201);
    }

    private double storedLat(UUID rider) {
        return Double.parseDouble((String) redis.opsForHash().get(RedisKeys.rider(rider), "lat"));
    }
}
