package com.tomato.live.riders;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.within;

import com.tomato.live.common.config.RedisKeys;
import com.tomato.live.common.geo.Geo;
import com.tomato.live.common.security.Role;
import com.tomato.live.riders.repository.LocationStore.Nearby;
import com.tomato.live.riders.service.SpeedModel;
import com.zaxxer.hikari.HikariDataSource;
import java.sql.Connection;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import javax.sql.DataSource;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.geo.Point;
import tools.jackson.databind.JsonNode;

/** {@code POST /api/riders/{id}/location} (PRD §3.4) and the nearest-rider search (§3.4a). */
class RiderLocationIT extends RidersITBase {

    private static final double LAT = 12.9716;
    private static final double LNG = 77.5946;
    private static final double METRES_PER_DEG_LAT = Math.toRadians(1) * Geo.EARTH_RADIUS_M;

    @Autowired
    private DataSource dataSource;

    // ------------------------------------------------------------------ happy path

    @Test
    void pingIs202StoredAndUpdatesGeoLastSeenAndHash() {
        UUID rider = newRider(false);
        long ts = redisNowMs() - 1_000;

        ApiResponse res = ping(rider, "{\"lat\":12.9716,\"lng\":77.5946,\"heading\":90.5,\"speed\":5.5,\"ts\":" + ts + "}");

        assertThat(res.status()).as(res.raw()).isEqualTo(202);
        assertThat(names(res.body())).containsExactly("stored");
        assertThat(res.body().get("stored").asBoolean()).isTrue();

        Point p = geo(rider);
        assertThat(p).isNotNull();
        assertThat(p.getY()).isCloseTo(LAT, within(1e-5));
        assertThat(p.getX()).isCloseTo(LNG, within(1e-5));
        assertThat(lastSeen(rider)).as("liveness on the Redis clock, not the ping ts")
                .isCloseTo((double) redisNowMs(), within(5_000.0))
                .isGreaterThan((double) ts);

        Map<Object, Object> h = hash(rider);
        assertThat(h).containsEntry("lat", "12.9716").containsEntry("lng", "77.5946")
                .containsEntry("heading", "90.5").containsEntry("speed", "5.5")
                .containsEntry("ts", Long.toString(ts)).containsKey("speed_ewma");
        assertThat(Double.parseDouble((String) h.get("speed_ewma"))).as("first sample = itself").isCloseTo(5.5, within(1e-9));
    }

    @Test
    void anOlderOrEqualTsIsStoredFalseAndLeavesThePositionButRefreshesLiveness() {
        UUID rider = newRider(false);
        long t = redisNowMs() - 10_000;
        assertThat(ping(rider, LAT, LNG, t).body().get("stored").asBoolean()).isTrue();
        makeStale(rider, 30_000);
        double staleScore = lastSeen(rider);

        ApiResponse older = ping(rider, LAT + 0.01, LNG + 0.01, t - 5_000);
        ApiResponse equal = ping(rider, LAT + 0.02, LNG + 0.02, t);

        for (ApiResponse res : List.of(older, equal)) {
            assertThat(res.status()).as(res.raw()).isEqualTo(202);
            assertThat(res.body().get("stored").asBoolean()).isFalse();
        }
        assertThat(geo(rider).getY()).isCloseTo(LAT, within(1e-5));
        assertThat(hash(rider)).containsEntry("lat", "12.9716").containsEntry("ts", Long.toString(t));
        assertThat(lastSeen(rider)).as("an out-of-order ping still proves the rider is alive")
                .isGreaterThan(staleScore + 20_000);

        ApiResponse newer = ping(rider, LAT + 0.03, LNG, t + 1);
        assertThat(newer.body().get("stored").asBoolean()).isTrue();
        assertThat(geo(rider).getY()).isCloseTo(LAT + 0.03, within(1e-5));
    }

    @Test
    void missingTsUsesServerTimeAndSecondsOrIsoAreAccepted() {
        UUID rider = newRider(false);
        long before = redisNowMs();
        assertThat(ping(rider, LAT, LNG).status()).isEqualTo(202);
        long stored = Long.parseLong((String) hash(rider).get("ts"));
        assertThat(stored).isBetween(before - 1, redisNowMs() + 1);

        UUID secs = newRider(false);
        long nowS = redisNowMs() / 1000;
        assertThat(ping(secs, "{\"lat\":1,\"lng\":2,\"ts\":" + nowS + "}").status()).isEqualTo(202);
        assertThat(hash(secs)).containsEntry("ts", Long.toString(nowS * 1000));

        UUID iso = newRider(false);
        assertThat(ping(iso, "{\"lat\":1,\"lng\":2,\"ts\":\"2026-12-22T10:00:00.250+05:30\"}").status()).isEqualTo(202);
        assertThat(hash(iso)).containsEntry("ts", Long.toString(Instant.parse("2026-12-22T04:30:00.250Z").toEpochMilli()));
    }

    @Test
    void aTsFarInTheFutureIsReplacedByServerTimeSoTheRiderIsNotFrozen() {
        UUID rider = newRider(false);
        long now = redisNowMs();
        assertThat(ping(rider, LAT, LNG, now + 86_400_000L).body().get("stored").asBoolean()).isTrue();
        assertThat(Long.parseLong((String) hash(rider).get("ts"))).isBetween(now - 1, redisNowMs() + 1);

        ApiResponse next = ping(rider, LAT + 0.01, LNG, redisNowMs() + 1_000);
        assertThat(next.body().get("stored").asBoolean()).isTrue();
        assertThat(geo(rider).getY()).isCloseTo(LAT + 0.01, within(1e-5));
    }

    @Test
    void aTsAheadOfTheServerWithinTheAllowedSkewIsKeptAsSent() {
        UUID rider = newRider(false);
        long ahead = redisNowMs() + properties.riders().maxClockSkew().toMillis() / 2;
        assertThat(ping(rider, LAT, LNG, ahead).body().get("stored").asBoolean()).isTrue();
        assertThat(hash(rider)).as("only a ts beyond max-clock-skew is replaced").containsEntry("ts", Long.toString(ahead));
        assertThat(ping(rider, LAT + 0.01, LNG, ahead - 1).body().get("stored").asBoolean())
                .as("ordering still uses the sent ts").isFalse();
    }

    @Test
    void theOtherAliasesAndANumericStringTsAreTolerated() {
        long now = redisNowMs();
        UUID lon = newRider(false);
        assertThat(ping(lon, "{\"lat\":10.5,\"lon\":76.25,\"time\":" + now + "}").status()).isEqualTo(202);
        assertThat(hash(lon)).containsEntry("lng", "76.25").containsEntry("ts", Long.toString(now));
        UUID lng = newRider(false);
        assertThat(ping(lng, "{\"lat\":10.5,\"long\":76.5,\"ts\":\"" + now + "\"}").status()).isEqualTo(202);
        assertThat(hash(lng)).containsEntry("lng", "76.5").containsEntry("ts", Long.toString(now));
        assertThat(ping(lng, "{\"lat\":10.5,\"lng\":76.5,\"ts\":null}").status()).as("null ts = server time")
                .isEqualTo(202);
    }

    @Test
    void aliasesAndUnknownFieldsAreTolerated() {
        UUID rider = newRider(false);
        ApiResponse res = ping(rider, "{\"latitude\":10.5,\"longitude\":76.25,\"bearing\":10,\"timestamp\":"
                + redisNowMs() + ",\"accuracy\":5,\"extra\":{\"x\":1}}");
        assertThat(res.status()).as(res.raw()).isEqualTo(202);
        assertThat(hash(rider)).containsEntry("lat", "10.5").containsEntry("lng", "76.25").containsEntry("heading", "10.0");
    }

    @Test
    void latitudeBeyondTheGeoIndexRangeIsAcceptedAndIndexedAtTheEdge() {
        UUID rider = newRider(false);
        assertThat(ping(rider, 89.0, 10.0).status()).isEqualTo(202);
        assertThat(hash(rider)).containsEntry("lat", "89.0");
        assertThat(geo(rider).getY()).isCloseTo(85.05112878, within(1e-4));
    }

    // ------------------------------------------------------------------ ownership

    @Test
    void anotherRidersIdOrANonRiderRoleIs403AndNothingIsWritten() {
        UUID owner = newRider(false);
        UUID other = newRider(false);
        String body = "{\"lat\":12.9,\"lng\":77.5}";

        assertErrorEnvelope(post(location(owner), tokenFor(other, Role.RIDER), body), 403, "FORBIDDEN");
        for (Role role : List.of(Role.CUSTOMER, Role.RESTAURANT, Role.ADMIN)) {
            assertErrorEnvelope(post(location(owner), tokenFor(owner, role), body), 403, "FORBIDDEN");
        }
        assertErrorEnvelope(post(location(owner), adminToken(), body), 403, "FORBIDDEN");
        ApiResponse anonymous = post(location(owner), null, body);
        assertErrorEnvelope(anonymous, 401, "UNAUTHENTICATED");

        assertThat(geo(owner)).isNull();
        assertThat(lastSeen(owner)).isNull();
        assertThat(hash(owner)).isEmpty();
        assertThat(inCameOnline(owner)).isFalse();
    }

    @Test
    void aTokenForARiderWithNoRowStillPingsAndOnlyAddsAGhostThatIsNeverOnline() {
        UUID ghost = UUID.randomUUID(); // valid JWT, no users / riders row (stale token after a reset)
        assertThat(ping(ghost, LAT, LNG).status()).isEqualTo(202);
        assertThat(geo(ghost)).isNotNull();
        presence.flushCameOnline();
        assertThat(jdbc.sql("SELECT count(*) FROM riders WHERE id = :id").param("id", ghost).query(Long.class).single())
                .isZero();
        redis.opsForZSet().remove(RedisKeys.RIDERS_LAST_SEEN, ghost.toString());
        redis.opsForGeo().remove(RedisKeys.RIDERS_GEO, ghost.toString());
    }

    // ------------------------------------------------------------------ validation

    @Test
    void badValuesAre400ValidationFailedAndNothingIsStored() {
        UUID rider = newRider(false);
        Map<String, String> cases = new LinkedHashMap<>();
        cases.put("{\"lat\":90.0001,\"lng\":0}", "lat");
        cases.put("{\"lat\":-91,\"lng\":0}", "lat");
        cases.put("{\"lat\":0,\"lng\":180.5}", "lng");
        cases.put("{\"lat\":0,\"lng\":-181}", "lng");
        cases.put("{\"lng\":0}", "lat");
        cases.put("{\"lat\":0}", "lng");
        cases.put("{\"lat\":0,\"lng\":0,\"heading\":360}", "heading");
        cases.put("{\"lat\":0,\"lng\":0,\"heading\":-0.1}", "heading");
        cases.put("{\"lat\":0,\"lng\":0,\"speed\":-1}", "speed");
        cases.put("{\"lat\":0,\"lng\":0,\"speed\":" + (properties.riders().pingMaxSpeedMps() + 0.1) + "}", "speed");
        cases.put("{\"lat\":0,\"lng\":0,\"ts\":\"next tuesday\"}", "ts");
        cases.put("{\"lat\":0,\"lng\":0,\"ts\":-5}", "ts");
        cases.put("{\"lat\":0,\"lng\":0,\"ts\":true}", "ts");
        // an unquoted overflowing ts becomes DoubleNode(±Infinity): 400 on ts, never a 500
        cases.put("{\"lat\":1,\"lng\":2,\"ts\":1e999}", "ts");
        cases.put("{\"lat\":1,\"lng\":2,\"ts\":-1e999}", "ts");
        cases.forEach((body, field) -> {
            ApiResponse res = ping(rider, body);
            assertErrorEnvelope(res, 400, "VALIDATION_FAILED");
            List<String> fields = new ArrayList<>();
            res.error().get("details").get("fields").forEach(f -> fields.add(f.get("field").asString()));
            assertThat(fields).as(body).contains(field);
        });
        // non-finite numbers (1e999 overflows a double) must be refused at the edge, never reach the Lua script
        for (String body : List.of("{\"lat\":\"north\",\"lng\":0}", "not json", "", "[]",
                "{\"lat\":1e999,\"lng\":0}", "{\"lat\":-1e999,\"lng\":0}", "{\"lat\":0,\"lng\":1e999}",
                "{\"lat\":0,\"lng\":0,\"speed\":1e999}", "{\"lat\":0,\"lng\":0,\"heading\":1e999}")) {
            assertErrorEnvelope(ping(rider, body), 400, "VALIDATION_FAILED");
        }
        assertErrorEnvelope(post("/api/riders/not-a-uuid/location", tokenFor(rider, Role.RIDER), "{\"lat\":0,\"lng\":0}"),
                400, "VALIDATION_FAILED");

        assertThat(geo(rider)).isNull();
        assertThat(lastSeen(rider)).isNull();
        assertThat(hash(rider)).isEmpty();
    }

    @Test
    void boundaryValuesAreAccepted() {
        UUID rider = newRider(false);
        for (String body : List.of("{\"lat\":90,\"lng\":180}", "{\"lat\":-90,\"lng\":-180}",
                "{\"lat\":0,\"lng\":0,\"heading\":0,\"speed\":0}",
                "{\"lat\":0,\"lng\":0,\"heading\":359.99,\"speed\":" + properties.riders().pingMaxSpeedMps() + "}")) {
            assertThat(ping(rider, body).status()).as(body).isEqualTo(202);
        }
    }

    // ------------------------------------------------------------------ no Postgres on the hot path

    /**
     * Proof that a ping never touches Postgres, without a new Spring context: the test holds EVERY pooled
     * connection, so any DB access on the ping path (even a read, even opening a transaction) would wait the
     * 5 s connection-timeout and then fail with 503. Every ping must still answer 202 well under that.
     */
    @Test
    void pingsNeverTouchPostgresEvenWithTheConnectionPoolExhausted() throws Exception {
        UUID rider = newRider(false);
        assertThat(ping(rider, LAT, LNG).status()).isEqualTo(202); // warm up (JIT, script cache, came-online)
        HikariDataSource hikari = dataSource.unwrap(HikariDataSource.class);
        List<Connection> held = new ArrayList<>();
        try {
            for (int i = 0; i < hikari.getMaximumPoolSize(); i++) {
                held.add(hikari.getConnection());
            }
            assertThat(hikari.getHikariPoolMXBean().getIdleConnections()).isZero();

            long base = redisNowMs();
            for (int i = 1; i <= 100; i++) {
                long t0 = System.nanoTime();
                ApiResponse res = ping(rider, LAT + i * 1e-5, LNG, base + i);
                long ms = (System.nanoTime() - t0) / 1_000_000;
                assertThat(res.status()).as("ping %d: %s", i, res.raw()).isEqualTo(202);
                // loose on purpose (slow laptops): a DB wait would take >= the 5000 ms connection-timeout
                assertThat(ms).as("ping %d took %d ms; a DB wait would take >= 5000 ms", i, ms).isLessThan(4_000);
            }
            assertThat(hash(rider)).containsEntry("ts", Long.toString(base + 100));
        } finally {
            for (Connection c : held) {
                c.close();
            }
        }
    }

    // ------------------------------------------------------------------ EWMA in Lua == Java reference

    @Test
    void theSpeedEwmaWrittenByTheLuaScriptMatchesTheJavaReference() {
        SpeedModel model = SpeedModel.of(properties.riders());
        long gapMax = properties.dispatch().riderOffline().toMillis();
        UUID rider = newRider(false);
        long t0 = redisNowMs() - 600_000;

        record P(double lat, double lng, Double speed, long ts) {
        }
        List<P> pings = List.of(
                new P(12.9716, 77.5946, 5.0, t0),
                new P(12.9726, 77.5946, null, t0 + 5_000),       // derived: ~111 m in 5 s → clamped to max
                new P(12.97262, 77.5946, null, t0 + 10_000),     // derived: ~2 m in 5 s → clamped to min
                new P(12.9727, 77.5947, 0.5, t0 + 15_000),       // sent, below min → min
                new P(12.9728, 77.5948, 50.0, t0 + 20_000),      // sent, above max → max
                new P(12.9729, 77.5949, 6.3, t0 + 25_000),
                new P(12.97315, 77.5949, null, t0 + 30_000),     // derived, UNCLAMPED: ~28 m in 5 s = ~5.6 m/s
                new P(12.9800, 77.6000, null, t0 + 30_000 + gapMax + 1), // gap too long: no sample, EWMA kept
                new P(12.9801, 77.6000, null, t0 + 30_000 + gapMax + 1)); // same ts: ignored

        // the unclamped step really compares Lua's haversine + EWMA with Java's: its sample is inside (min, max)
        Double unclamped = SpeedModel.derivedSample(12.9729, 77.5949, t0 + 25_000, 12.97315, 77.5949, t0 + 30_000,
                gapMax);
        assertThat(unclamped).isNotNull().isCloseTo(5.56, within(0.1));
        assertThat(unclamped).isGreaterThan(model.minMps() + 1).isLessThan(model.maxMps() - 1);

        Double ewma = null;
        P prev = null;
        for (P p : pings) {
            StringBuilder body = new StringBuilder("{\"lat\":" + p.lat() + ",\"lng\":" + p.lng() + ",\"ts\":" + p.ts());
            if (p.speed() != null) {
                body.append(",\"speed\":").append(p.speed());
            }
            ApiResponse res = ping(rider, body.append('}').toString());
            boolean stored = prev == null || p.ts() > prev.ts();
            assertThat(res.body().get("stored").asBoolean()).isEqualTo(stored);
            if (stored) {
                Double sample = p.speed() != null ? p.speed()
                        : prev == null ? null
                        : SpeedModel.derivedSample(prev.lat(), prev.lng(), prev.ts(), p.lat(), p.lng(), p.ts(), gapMax);
                ewma = model.next(ewma, sample);
                prev = p;
            }
            double lua = Double.parseDouble((String) hash(rider).get("speed_ewma"));
            assertThat(lua).as("after ping at ts %d", p.ts()).isCloseTo(ewma, within(1e-9));
            assertThat(lua).isBetween(model.minMps() - 1e-12, model.maxMps() + 1e-12);
        }
    }

    // ------------------------------------------------------------------ rider:{id} TTL (ghost riders)

    /**
     * Review fix: a valid RIDER token for a rider whose row is gone (a ghost) kept {@code rider:{id}} forever.
     * Every ping, stored or not, now (re)sets the hash TTL ({@code app.riders.rider-hash-ttl}, 10 × the offline
     * window), so a hash nobody pings any more expires.
     */
    @Test
    void everyPingRefreshesTheRiderHashTtlSoAnAbandonedHashExpires() {
        long ttlMs = properties.riders().riderHashTtl().toMillis();
        UUID rider = newRider(false);
        long base = redisNowMs();
        assertThat(ping(rider, LAT, LNG, base).status()).isEqualTo(202);
        assertThat(hashTtlMs(rider)).as("set by the first ping").isBetween(ttlMs - 10_000, ttlMs);

        redis.expire(RedisKeys.rider(rider), Duration.ofSeconds(2));
        ApiResponse older = ping(rider, LAT, LNG, base - 1_000);
        assertThat(older.body().get("stored").asBoolean()).isFalse();
        assertThat(hashTtlMs(rider)).as("refreshed by an out-of-order ping too").isBetween(ttlMs - 10_000, ttlMs);

        redis.expire(RedisKeys.rider(rider), Duration.ofSeconds(2));
        assertThat(ping(rider, LAT + 0.001, LNG, base + 5_000).body().get("stored").asBoolean()).isTrue();
        assertThat(hashTtlMs(rider)).as("refreshed by a stored ping").isBetween(ttlMs - 10_000, ttlMs);

        // a ghost (no riders row): its hash expires like any abandoned one
        UUID ghost = UUID.randomUUID();
        assertThat(ping(ghost, LAT, LNG).status()).isEqualTo(202);
        assertThat(hashTtlMs(ghost)).isBetween(ttlMs - 10_000, ttlMs);
        redis.opsForZSet().remove(RedisKeys.RIDERS_LAST_SEEN, ghost.toString());
        redis.opsForGeo().remove(RedisKeys.RIDERS_GEO, ghost.toString());
        redis.opsForSet().remove(RedisKeys.RIDERS_CAME_ONLINE, ghost.toString());
    }

    private long hashTtlMs(UUID riderId) {
        Long ttl = redis.getExpire(RedisKeys.rider(riderId), TimeUnit.MILLISECONDS);
        assertThat(ttl).as("PTTL of rider:%s (-1 = no TTL, -2 = no key)", riderId).isNotNull().isPositive();
        return ttl;
    }

    // ------------------------------------------------------------------ nearest

    @Test
    void nearestReturnsRidersInsideTheRadiusClosestFirstWithDistances() {
        // a random spot far from every other test's riders (they live around Bengaluru)
        ThreadLocalRandom rnd = ThreadLocalRandom.current();
        double lat = -35 + rnd.nextDouble(5);
        double lng = 140 + rnd.nextDouble(5);
        UUID r100 = newRider(false);
        UUID r500 = newRider(false);
        UUID r2k = newRider(false);
        UUID r5k = newRider(false);
        // deliberately pinged out of distance order
        ping(r2k, lat + 2_000 / METRES_PER_DEG_LAT, lng);
        ping(r100, lat + 100 / METRES_PER_DEG_LAT, lng);
        ping(r5k, lat + 5_000 / METRES_PER_DEG_LAT, lng);
        ping(r500, lat - 500 / METRES_PER_DEG_LAT, lng);

        List<Nearby> within3k = store.nearest(lat, lng, 3_000, 10);
        assertThat(within3k).extracting(Nearby::riderId).containsExactly(r100, r500, r2k);
        assertThat(within3k.get(0).distanceM()).isCloseTo(100, within(2.0));
        assertThat(within3k.get(1).distanceM()).isCloseTo(500, within(5.0));
        assertThat(within3k.get(2).distanceM()).isCloseTo(2_000, within(20.0));

        assertThat(store.nearest(lat, lng, 3_000, 2)).extracting(Nearby::riderId).containsExactly(r100, r500);
        assertThat(store.nearest(lat, lng, 300, 10)).extracting(Nearby::riderId).containsExactly(r100);
        assertThat(store.nearest(lat, lng, 10_000, 10)).extracting(Nearby::riderId).containsExactly(r100, r500, r2k, r5k);

        ApiResponse admin = get("/api/admin/riders/nearby?lat=" + lat + "&lng=" + lng + "&radius_m=3000", adminToken());
        assertThat(admin.status()).as(admin.raw()).isEqualTo(200);
        List<String> ids = new ArrayList<>();
        for (JsonNode r : admin.body().get("riders")) {
            assertThat(names(r)).containsExactlyInAnyOrder("id", "distance_m");
            ids.add(r.get("id").asString());
        }
        assertThat(ids).containsExactly(r100.toString(), r500.toString(), r2k.toString());

        assertErrorEnvelope(get("/api/admin/riders/nearby?lat=" + lat + "&lng=" + lng, tokenFor(r100, Role.RIDER)),
                403, "FORBIDDEN");
        assertErrorEnvelope(get("/api/admin/riders/nearby?lat=91&lng=0", adminToken()), 400, "VALIDATION_FAILED");
        assertErrorEnvelope(get("/api/admin/riders/nearby?lat=0&lng=0&radius_m=0", adminToken()), 400,
                "VALIDATION_FAILED");
    }

    @Test
    void nearestOnAnEmptyAreaIsEmpty() {
        assertThat(store.nearest(-80, -170, 5_000, 10)).isEmpty();
    }
}
