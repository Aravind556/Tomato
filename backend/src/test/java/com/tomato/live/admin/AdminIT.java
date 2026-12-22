package com.tomato.live.admin;

import static org.assertj.core.api.Assertions.assertThat;

import com.tomato.live.common.security.Role;
import com.tomato.live.testsupport.IntegrationTestBase;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;

class AdminIT extends IntegrationTestBase {

    @Test
    void ridersListShowsCapacityLoadAndPresence() {
        JsonNode created = post("/api/eval/actors", null, """
                {"riders":2,"near":{"lat":12.9716,"lng":77.5946},"rider_capacity":3}
                """).body();
        String riderId = created.get("riders").get(0).get("id").asString();

        ApiResponse res = get("/api/admin/riders", adminToken());

        assertThat(res.status()).isEqualTo(200);
        JsonNode match = null;
        for (JsonNode r : res.body().get("riders")) {
            if (r.get("id").asString().equals(riderId)) {
                match = r;
            }
        }
        assertThat(match).isNotNull();
        assertThat(names(match)).containsExactlyInAnyOrder("id", "capacity", "active_load", "pending_offers",
                "online", "last_seen_at");
        assertThat(match.get("capacity").asInt()).isEqualTo(3);
        assertThat(match.get("online").asBoolean()).isTrue();
        assertThat(match.get("last_seen_at").asString()).matches("\\d{4}-\\d{2}-\\d{2}T.*");
    }

    @Test
    void metricsShowTheDbPool() {
        ApiResponse res = get("/api/admin/metrics", adminToken());

        assertThat(res.status()).isEqualTo(200);
        assertThat(names(res.body())).contains("db_pool");
        JsonNode pool = res.body().get("db_pool");
        assertThat(names(pool)).containsExactlyInAnyOrder("active", "idle", "pending", "total", "max");
        for (String field : names(pool)) {
            assertThat(pool.get(field).isIntegralNumber()).as(field).isTrue();
            assertThat(pool.get(field).asInt()).as(field).isGreaterThanOrEqualTo(0);
        }
        assertThat(pool.get("max").asInt()).isEqualTo(20);
        assertThat(pool.get("total").asInt()).isLessThanOrEqualTo(20);

        assertErrorEnvelope(get("/api/admin/metrics", tokenFor(UUID.randomUUID(), Role.CUSTOMER)), 403,
                "FORBIDDEN");
    }

    @Test
    void invariantsAreZeroOnCleanDataAndDetectViolations() {
        String admin = adminToken();
        ApiResponse clean = get("/api/admin/invariants", admin);
        assertThat(clean.status()).isEqualTo(200);
        assertThat(names(clean.body())).containsExactlyInAnyOrder("double_assigned_orders", "riders_over_capacity");

        long baseDouble = clean.body().get("double_assigned_orders").asLong();
        long baseOver = clean.body().get("riders_over_capacity").asLong();
        assertThat(baseDouble).isZero();
        assertThat(baseOver).isZero();

        UUID restaurant = insertRestaurant();
        UUID customer = insertUser(Role.CUSTOMER);
        UUID riderA = insertRider(1);
        UUID riderB = insertRider(1);
        // Order says rider A, but the accepted offer belongs to rider B → double assignment.
        UUID mismatched = insertOrder(customer, restaurant, riderA, "READY", "inv-1");
        insertOffer(mismatched, riderB, "ACCEPTED");
        // Rider A (capacity 1) actually holds a second live order → over capacity.
        UUID second = insertOrder(customer, restaurant, riderA, "PICKED_UP", "inv-2");
        try {
            JsonNode dirty = get("/api/admin/invariants", admin).body();
            assertThat(dirty.get("double_assigned_orders").asLong()).isEqualTo(1);
            assertThat(dirty.get("riders_over_capacity").asLong()).isEqualTo(1);
        } finally {
            jdbc.sql("DELETE FROM offers WHERE order_id IN (:a, :b)").param("a", mismatched).param("b", second).update();
            jdbc.sql("DELETE FROM orders WHERE id IN (:a, :b)").param("a", mismatched).param("b", second).update();
        }
        assertThat(get("/api/admin/invariants", admin).body().get("double_assigned_orders").asLong()).isZero();
    }
}
