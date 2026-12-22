package com.tomato.live.eval;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.within;

import com.tomato.live.common.config.AppProperties;
import com.tomato.live.common.config.RedisKeys;
import com.tomato.live.common.security.JwtService;
import com.tomato.live.testsupport.IntegrationTestBase;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.geo.Point;
import org.springframework.http.HttpMethod;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import tools.jackson.databind.JsonNode;

class EvalActorsIT extends IntegrationTestBase {

    private static final double NEAR_LAT = 12.9716;
    private static final double NEAR_LNG = 77.5946;

    @Autowired
    JwtDecoder jwtDecoder;

    @Autowired
    AppProperties properties;

    private ApiResponse createActors(String body) {
        return post("/api/eval/actors", null, body);
    }

    @Test
    void returnsExactBriefShapeAndCounts() {
        ApiResponse res = createActors("""
                {"riders":3,"restaurants":2,"customers":4,"near":{"lat":12.9716,"lng":77.5946},"rider_capacity":3}
                """);

        assertThat(res.status()).as(res.raw()).isEqualTo(200);
        JsonNode body = res.body();
        assertThat(names(body)).containsExactly("riders", "restaurants", "customers");
        assertThat(body.get("riders")).hasSize(3);
        assertThat(body.get("restaurants")).hasSize(2);
        assertThat(body.get("customers")).hasSize(4);
        for (JsonNode rider : body.get("riders")) {
            assertThat(names(rider)).containsExactlyInAnyOrder("id", "token", "capacity");
            assertThat(rider.get("capacity").asInt()).isEqualTo(3);
            UUID.fromString(rider.get("id").asString());
            assertThat(rider.get("token").asString()).isNotBlank();
        }
        for (String group : List.of("restaurants", "customers")) {
            for (JsonNode actor : body.get(group)) {
                assertThat(names(actor)).containsExactlyInAnyOrder("id", "token");
            }
        }
    }

    @Test
    void tokensCarryActorIdAndRoleAndAuthenticate() {
        JsonNode body = createActors("""
                {"riders":1,"restaurants":1,"customers":1,"near":{"lat":12.9716,"lng":77.5946}}
                """).body();

        assertTokenFor(body.get("riders").get(0), "RIDER");
        assertTokenFor(body.get("restaurants").get(0), "RESTAURANT");
        assertTokenFor(body.get("customers").get(0), "CUSTOMER");

        // A valid non-admin token passes authentication (403 on an admin route, not 401).
        String riderToken = body.get("riders").get(0).get("token").asString();
        assertErrorEnvelope(get("/api/admin/riders", riderToken), 403, "FORBIDDEN");
    }

    private void assertTokenFor(JsonNode actor, String role) {
        Jwt jwt = jwtDecoder.decode(actor.get("token").asString());
        assertThat(jwt.getSubject()).isEqualTo(actor.get("id").asString());
        assertThat(jwt.getClaimAsString(JwtService.ROLE_CLAIM)).isEqualTo(role);
    }

    @Test
    void ridersAreOnlineInDbAndIndexedInRedisWithin2Km() {
        JsonNode body = createActors("""
                {"riders":5,"near":{"lat":12.9716,"lng":77.5946},"rider_capacity":2}
                """).body();
        long dbNowMs = jdbc.sql("SELECT floor(extract(epoch FROM now()) * 1000)::bigint").query(Long.class).single();

        for (JsonNode rider : body.get("riders")) {
            UUID id = UUID.fromString(rider.get("id").asString());
            Map<String, Object> row = jdbc.sql("""
                            SELECT r.capacity, r.active_load, r.pending_offers, r.online, r.last_seen_at, r.user_id, u.role
                            FROM riders r JOIN users u ON u.id = r.user_id WHERE r.id = :id
                            """).param("id", id).query().singleRow();
            assertThat(row.get("capacity")).isEqualTo(2);
            assertThat(row.get("active_load")).isEqualTo(0);
            assertThat(row.get("pending_offers")).isEqualTo(0);
            assertThat(row.get("online")).isEqualTo(true);
            assertThat(row.get("last_seen_at")).isNotNull();
            assertThat(row.get("user_id")).isEqualTo(id);
            assertThat(row.get("role")).isEqualTo("RIDER");

            List<Point> pos = redis.opsForGeo().position(RedisKeys.RIDERS_GEO, id.toString());
            assertThat(pos).hasSize(1).doesNotContainNull();
            assertThat(haversineM(NEAR_LAT, NEAR_LNG, pos.get(0).getY(), pos.get(0).getX())).isLessThanOrEqualTo(2_001);

            Double lastSeen = redis.opsForZSet().score(RedisKeys.RIDERS_LAST_SEEN, id.toString());
            assertThat(lastSeen).isNotNull();
            // D19: a never-pinged rider's liveness score is its seed time shifted by (never-pinged window -
            // offline window), so the sweep takes it only after the never-pinged window
            long shift = properties.riders().neverPingedOfflineAfter().minus(properties.dispatch().riderOffline())
                    .toMillis();
            assertThat(lastSeen).isCloseTo((double) (dbNowMs + shift), within(60_000.0));
        }
    }

    @Test
    void restaurantsArePlacedWithin3KmWithPrepTimeBetween10And20() {
        JsonNode body = createActors("""
                {"restaurants":20,"near":{"lat":12.9716,"lng":77.5946}}
                """).body();

        for (JsonNode restaurant : body.get("restaurants")) {
            Map<String, Object> row = jdbc.sql("SELECT lat, lng, prep_minutes, user_id FROM restaurants WHERE id = :id")
                    .param("id", UUID.fromString(restaurant.get("id").asString())).query().singleRow();
            double d = haversineM(NEAR_LAT, NEAR_LNG, (Double) row.get("lat"), (Double) row.get("lng"));
            assertThat(d).isLessThanOrEqualTo(3_001);
            assertThat((Integer) row.get("prep_minutes")).isBetween(10, 20);
            assertThat(row.get("user_id").toString()).isEqualTo(restaurant.get("id").asString());
        }
    }

    @Test
    void defaultsApplyWhenFieldsAreOmittedAndUnknownFieldsAreIgnored() {
        ApiResponse empty = createActors("{}");
        assertThat(empty.status()).isEqualTo(200);
        assertThat(empty.body().get("riders")).isEmpty();
        assertThat(empty.body().get("restaurants")).isEmpty();
        assertThat(empty.body().get("customers")).isEmpty();

        ApiResponse noBody = request(HttpMethod.POST, "/api/eval/actors", null, null, Map.of());
        assertThat(noBody.status()).as(noBody.raw()).isEqualTo(200);
        assertThat(names(noBody.body())).containsExactly("riders", "restaurants", "customers");

        ApiResponse lenient = createActors("""
                {"riders":1,"near":{"lat":12.9716,"lng":77.5946,"alt":3},"unknown_field":true}
                """);
        assertThat(lenient.status()).isEqualTo(200);
        assertThat(lenient.body().get("riders").get(0).get("capacity").asInt()).isEqualTo(2);
    }

    @Test
    void createsOneHundredRiders() {
        ApiResponse res = createActors("""
                {"riders":100,"restaurants":10,"customers":50,"near":{"lat":12.9716,"lng":77.5946},"rider_capacity":2}
                """);

        assertThat(res.status()).isEqualTo(200);
        assertThat(res.body().get("riders")).hasSize(100);
        List<String> ids = new ArrayList<>();
        res.body().get("riders").forEach(r -> ids.add(r.get("id").asString()));
        assertThat(redis.opsForGeo().position(RedisKeys.RIDERS_GEO, ids.toArray(String[]::new))).doesNotContainNull();
        assertThat(jdbc.sql("SELECT count(*) FROM riders WHERE id::text IN (:ids) AND online")
                .param("ids", ids).query(Long.class).single()).isEqualTo(100L);
    }

    @Test
    void rejectsOutOfRangeValuesWithFieldDetails() {
        ApiResponse res = createActors("""
                {"riders":1001,"restaurants":-1,"customers":0,"near":{"lat":91,"lng":-181},"rider_capacity":51}
                """);

        assertErrorEnvelope(res, 400, "VALIDATION_FAILED");
        List<String> fields = new ArrayList<>();
        res.error().get("details").get("fields").forEach(f -> fields.add(f.get("field").asString()));
        assertThat(fields).containsExactlyInAnyOrder("riders", "restaurants", "near.lat", "near.lng", "rider_capacity");

        assertErrorEnvelope(createActors("{\"riders\":1,\"rider_capacity\":0}"), 400, "VALIDATION_FAILED");
        assertErrorEnvelope(createActors("{\"riders\":1,\"near\":{\"lat\":12.9}}"), 400, "VALIDATION_FAILED");
    }

    static double haversineM(double lat1, double lng1, double lat2, double lng2) {
        double r = 6_371_000;
        double dLat = Math.toRadians(lat2 - lat1);
        double dLng = Math.toRadians(lng2 - lng1);
        double a = Math.sin(dLat / 2) * Math.sin(dLat / 2)
                + Math.cos(Math.toRadians(lat1)) * Math.cos(Math.toRadians(lat2)) * Math.sin(dLng / 2) * Math.sin(dLng / 2);
        return 2 * r * Math.asin(Math.sqrt(a));
    }
}
