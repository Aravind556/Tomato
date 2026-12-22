package com.tomato.live.orders;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Collectors;
import org.junit.jupiter.api.Test;

/** PRD step 2 checkpoint: 20 parallel same-key POSTs create exactly one order. */
class OrderIdempotencyConcurrencyIT extends OrdersITBase {

    private static final int THREADS = 20;

    @Test
    void twentyParallelSameKeyRequestsCreateExactlyOneOrderAndAllReturnIt() throws Exception {
        Actors a = actors();
        String key = "race-" + UUID.randomUUID();
        // no dropoff: every request picks its own random point, which must not break the replay match
        String body = "{\"restaurant_id\":\"" + a.restaurant() + "\",\"items\":[{\"name\":\"Thali\",\"qty\":2}]}";

        List<ApiResponse> responses = concurrently(THREADS, () -> createOrder(a.customerToken(), key, body));

        assertThat(responses).extracting(ApiResponse::status).as("statuses")
                .allSatisfy(s -> assertThat(s).isIn(200, 201));
        assertThat(responses.stream().filter(r -> r.status() == 201).count()).isEqualTo(1);
        assertThat(responses.stream().filter(r -> r.status() == 200))
                .hasSize(THREADS - 1)
                .allSatisfy(r -> assertThat(r.headers().getFirst("Idempotent-Replayed")).isEqualTo("true"));
        Set<String> ids = responses.stream().map(r -> r.body().get("id").asString()).collect(Collectors.toSet());
        assertThat(ids).hasSize(1);
        Set<String> totals = responses.stream().map(r -> r.body().get("total").decimalValue().toPlainString())
                .collect(Collectors.toSet());
        assertThat(totals).hasSize(1);

        // SQL invariants
        UUID id = UUID.fromString(ids.iterator().next());
        assertThat(jdbc.sql("SELECT count(*) FROM orders WHERE customer_id = :c AND idempotency_key = :k")
                .param("c", a.customer()).param("k", key).query(Integer.class).single()).isEqualTo(1);
        assertThat(orderCount(a.customer())).isEqualTo(1);
        assertThat(eventCount(id, "ORDER_PLACED")).isEqualTo(1);
        assertThat(eventCount(id, "ORDER_CREATE_REPLAYED")).isEqualTo(THREADS - 1);
    }

    @Test
    void parallelSameKeyWithDifferentBodiesCreateOneOrderAndRejectTheRest() throws Exception {
        Actors a = actors();
        String key = "race-" + UUID.randomUUID();
        AtomicInteger n = new AtomicInteger();

        List<ApiResponse> responses = concurrently(10, () -> createOrder(a.customerToken(), key,
                "{\"restaurant_id\":\"" + a.restaurant() + "\",\"items\":[{\"name\":\"Thali\",\"qty\":"
                        + n.incrementAndGet() + "}]}"));

        assertThat(responses.stream().filter(r -> r.status() == 201).count()).isEqualTo(1);
        assertThat(responses.stream().filter(r -> r.status() == 422))
                .hasSize(9)
                .allSatisfy(r -> assertErrorEnvelope(r, 422, "IDEMPOTENCY_KEY_REUSED"));
        assertThat(orderCount(a.customer())).isEqualTo(1);
        // a 422 writes nothing: one ORDER_PLACED, no replay events
        UUID id = UUID.fromString(responses.stream().filter(r -> r.status() == 201).findFirst().orElseThrow()
                .body().get("id").asString());
        assertThat(eventCount(id, "ORDER_PLACED")).isEqualTo(1);
        assertThat(eventCount(id, "ORDER_CREATE_REPLAYED")).isZero();
    }
}
