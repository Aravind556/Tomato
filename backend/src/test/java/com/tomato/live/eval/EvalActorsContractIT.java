package com.tomato.live.eval;

import static org.assertj.core.api.Assertions.assertThat;

import com.tomato.live.common.config.AppProperties;
import com.tomato.live.common.config.RedisKeys;
import com.tomato.live.common.security.Role;
import com.tomato.live.testsupport.IntegrationTestBase;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import tools.jackson.databind.JsonNode;

/**
 * Frozen grader contract for {@code POST /api/eval/actors} (CLAUDE.md §1): exact keys and JSON types
 * at every level, {@code rider_capacity} honoured end to end, actors persisted with the right role,
 * riders (and only riders) seeded into the Redis hot index, and parallel calls never colliding.
 */
class EvalActorsContractIT extends IntegrationTestBase {

    private static final String NEAR = "\"near\":{\"lat\":12.9716,\"lng\":77.5946}";

    @Autowired
    AppProperties properties;

    private ApiResponse createActors(String body) {
        return post("/api/eval/actors", null, body);
    }

    @Test
    void everyLevelHasExactlyTheBriefKeysWithTheRightJsonTypes() {
        ApiResponse res = createActors("{\"riders\":2,\"restaurants\":2,\"customers\":2," + NEAR
                + ",\"rider_capacity\":3}");

        assertThat(res.status()).as(res.raw()).isEqualTo(200);
        assertThat(res.headers().getContentType().toString()).startsWith("application/json");
        JsonNode body = res.body();
        assertThat(names(body)).containsExactlyInAnyOrder("riders", "restaurants", "customers");
        for (String group : List.of("riders", "restaurants", "customers")) {
            assertThat(body.get(group).isArray()).as(group).isTrue();
            assertThat(body.get(group)).as(group).hasSize(2);
        }
        for (JsonNode rider : body.get("riders")) {
            assertThat(names(rider)).containsExactlyInAnyOrder("id", "token", "capacity");
            assertActorIdAndToken(rider);
            // A number, not "3" and not 3.0: the grader reads capacity as an integer.
            assertThat(rider.get("capacity").isInt()).as("capacity is a JSON integer: %s", rider).isTrue();
            assertThat(rider.get("capacity").asInt()).isEqualTo(3);
        }
        for (String group : List.of("restaurants", "customers")) {
            for (JsonNode actor : body.get(group)) {
                assertThat(names(actor)).as(group).containsExactlyInAnyOrder("id", "token");
                assertActorIdAndToken(actor);
            }
        }
    }

    private static void assertActorIdAndToken(JsonNode actor) {
        assertThat(actor.get("id").isString()).as("id is a JSON string: %s", actor).isTrue();
        UUID.fromString(actor.get("id").asString());
        assertThat(actor.get("token").isString()).isTrue();
        assertThat(actor.get("token").asString().split("\\.")).as("compact JWS").hasSize(3);
    }

    @Test
    void riderCapacityIsHonouredInResponseDatabaseAndAdminView() {
        String admin = adminToken();
        for (int capacity : new int[] {1, 4, 5, 50}) {
            JsonNode body = createActors("{\"riders\":3," + NEAR + ",\"rider_capacity\":" + capacity + "}").body();

            List<String> ids = new ArrayList<>();
            for (JsonNode rider : body.get("riders")) {
                assertThat(rider.get("capacity").asInt()).isEqualTo(capacity);
                ids.add(rider.get("id").asString());
            }
            List<Integer> dbCapacities = jdbc.sql("SELECT capacity FROM riders WHERE id::text IN (:ids)")
                    .param("ids", ids).query(Integer.class).list();
            assertThat(dbCapacities).hasSize(3).containsOnly(capacity);

            JsonNode adminRiders = get("/api/admin/riders", admin).body().get("riders");
            int seen = 0;
            for (JsonNode r : adminRiders) {
                if (ids.contains(r.get("id").asString())) {
                    assertThat(r.get("capacity").asInt()).isEqualTo(capacity);
                    seen++;
                }
            }
            assertThat(seen).isEqualTo(3);
        }
    }

    @Test
    void actorsArePersistedWithTheirRoleAndIdsAreUniqueAcrossGroups() {
        JsonNode body = createActors("{\"riders\":3,\"restaurants\":3,\"customers\":3," + NEAR + "}").body();

        Set<String> all = new HashSet<>();
        Map<String, String> expectedRole = Map.of("riders", "RIDER", "restaurants", "RESTAURANT",
                "customers", "CUSTOMER");
        expectedRole.forEach((group, role) -> body.get(group).forEach(actor -> {
            String id = actor.get("id").asString();
            all.add(id);
            String dbRole = jdbc.sql("SELECT role FROM users WHERE id = :id").param("id", UUID.fromString(id))
                    .query(String.class).single();
            assertThat(dbRole).as("%s %s", group, id).isEqualTo(role);
        }));
        assertThat(all).hasSize(9);
        // Eval actors never get login credentials.
        assertThat(jdbc.sql("SELECT count(*) FROM users WHERE id::text IN (:ids) AND password_hash IS NOT NULL")
                .param("ids", List.copyOf(all)).query(Long.class).single()).isZero();
    }

    @Test
    void everyActorTokenAuthenticatesAndGetsForbiddenNotUnauthenticatedOnAdminRoutes() {
        JsonNode body = createActors("{\"riders\":1,\"restaurants\":1,\"customers\":1," + NEAR + "}").body();

        for (String group : List.of("riders", "restaurants", "customers")) {
            String token = body.get(group).get(0).get("token").asString();
            assertErrorEnvelope(get("/api/admin/invariants", token), 403, "FORBIDDEN");
            assertErrorEnvelope(get("/api/admin/riders?access_token=" + token, null), 403, "FORBIDDEN");
        }
    }

    @Test
    void onlyRidersAreIndexedInRedisAndLastSeenScoreIsTheDbLastSeenAt() {
        JsonNode body = createActors("{\"riders\":4,\"restaurants\":2,\"customers\":2," + NEAR + "}").body();

        for (String group : List.of("restaurants", "customers")) {
            for (JsonNode actor : body.get(group)) {
                String id = actor.get("id").asString();
                assertThat(redis.opsForGeo().position(RedisKeys.RIDERS_GEO, id)).as(group).containsOnlyNulls();
                assertThat(redis.opsForZSet().score(RedisKeys.RIDERS_LAST_SEEN, id)).as(group).isNull();
            }
        }
        for (JsonNode rider : body.get("riders")) {
            UUID id = UUID.fromString(rider.get("id").asString());
            long lastSeenAtMs = jdbc.sql("""
                            SELECT floor(extract(epoch FROM last_seen_at) * 1000)::bigint FROM riders WHERE id = :id
                            """).param("id", id).query(Long.class).single();
            Double score = redis.opsForZSet().score(RedisKeys.RIDERS_LAST_SEEN, id.toString());
            assertThat(score).as("riders:last_seen has the seeded rider").isNotNull();
            // D19: the score is the never-pinged liveness deadline, shifted from the seed instant; the seed
            // instant itself (also Postgres last_seen_at) is seeded_at in the rider hash
            long shift = properties.riders().neverPingedOfflineAfter().minus(properties.dispatch().riderOffline())
                    .toMillis();
            assertThat(score.longValue()).isEqualTo(lastSeenAtMs + shift);
            assertThat(redis.opsForHash().get(RedisKeys.rider(id), "seeded_at"))
                    .as("seeded_at is the Redis-clock instant also stored as last_seen_at")
                    .isEqualTo(Long.toString(lastSeenAtMs));
        }
    }

    @Test
    void parallelCallsAllSucceedWithDisjointActorsAllIndexed() throws Exception {
        int calls = 8;
        int ridersPerCall = 10;
        ExecutorService pool = Executors.newFixedThreadPool(calls);
        CountDownLatch start = new CountDownLatch(1);
        try {
            List<Future<ApiResponse>> futures = new ArrayList<>();
            for (int i = 0; i < calls; i++) {
                futures.add(pool.submit(() -> {
                    start.await();
                    return createActors("{\"riders\":" + ridersPerCall + ",\"restaurants\":2,\"customers\":5,"
                            + NEAR + ",\"rider_capacity\":2}");
                }));
            }
            start.countDown();

            Set<String> riderIds = new HashSet<>();
            for (Future<ApiResponse> f : futures) {
                ApiResponse res = f.get(60, TimeUnit.SECONDS);
                assertThat(res.status()).as(res.raw()).isEqualTo(200);
                res.body().get("riders").forEach(r -> riderIds.add(r.get("id").asString()));
            }
            assertThat(riderIds).hasSize(calls * ridersPerCall);
            assertThat(jdbc.sql("SELECT count(*) FROM riders WHERE id::text IN (:ids) AND online AND capacity = 2")
                    .param("ids", List.copyOf(riderIds)).query(Long.class).single())
                    .isEqualTo((long) calls * ridersPerCall);
            assertThat(redis.opsForGeo().position(RedisKeys.RIDERS_GEO, riderIds.toArray(String[]::new)))
                    .doesNotContainNull();
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void wrongJsonTypesAndMalformedBodiesAre400EnvelopesAndCreateNothing() {
        long usersBefore = jdbc.sql("SELECT count(*) FROM users").query(Long.class).single();
        long adminsBefore = jdbc.sql("SELECT count(*) FROM users WHERE role = 'ADMIN'").query(Long.class).single();

        assertErrorEnvelope(createActors("{\"riders\":\"two\"}"), 400, "VALIDATION_FAILED");
        assertErrorEnvelope(createActors("{\"riders\": "), 400, "VALIDATION_FAILED");
        assertErrorEnvelope(createActors("{\"riders\":1,\"near\":{\"lat\":\"north\",\"lng\":77.5}}"), 400,
                "VALIDATION_FAILED");
        // D10: rider_capacity is accepted in 1..50.
        assertErrorEnvelope(createActors("{\"riders\":2,\"customers\":2," + NEAR + ",\"rider_capacity\":51}"), 400,
                "VALIDATION_FAILED");
        assertErrorEnvelope(createActors("{\"riders\":2,\"customers\":2," + NEAR + ",\"rider_capacity\":0}"), 400,
                "VALIDATION_FAILED");

        assertThat(jdbc.sql("SELECT count(*) FROM users").query(Long.class).single()).isEqualTo(usersBefore);
        assertThat(jdbc.sql("SELECT count(*) FROM users WHERE role = :r").param("r", Role.ADMIN.name())
                .query(Long.class).single()).isEqualTo(adminsBefore);
    }
}
