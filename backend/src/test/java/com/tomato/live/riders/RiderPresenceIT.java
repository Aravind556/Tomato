package com.tomato.live.riders;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.within;
import static org.awaitility.Awaitility.await;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.tomato.live.common.config.RedisKeys;
import com.tomato.live.common.redis.RedisUnavailableException;
import com.tomato.live.eval.service.EvalService;
import com.tomato.live.riders.repository.LocationStore;
import com.tomato.live.common.geo.Geo;
import com.tomato.live.common.security.Role;
import com.tomato.live.riders.repository.LocationStore.Nearby;
import com.tomato.live.riders.repository.LocationStore.PingResult;
import com.tomato.live.riders.service.RiderPresenceService.ReconcileResult;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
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
import org.mockito.Mockito;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.core.io.ClassPathResource;
import org.springframework.dao.QueryTimeoutException;
import org.springframework.data.geo.Point;
import org.springframework.data.redis.core.RedisCallback;
import org.springframework.data.redis.core.ZSetOperations;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.test.util.AopTestUtils;
import org.springframework.test.util.ReflectionTestUtils;
import tools.jackson.databind.JsonNode;

/**
 * Presence between Redis and Postgres (D17): batched came-online flush, the 60 s offline sweep, RIDER_WENT_OFFLINE,
 * reconcile, eval seeding. The scheduled workers also run in this context; each test drives the work directly
 * and asserts end states, which are the same whichever worker got there first.
 */
class RiderPresenceIT extends RidersITBase {

    private static final double LAT = 12.9716;
    private static final double LNG = 77.5946;

    @Autowired
    private EvalService evalService;

    private long offlineMs() {
        return properties.dispatch().riderOffline().toMillis();
    }

    // ------------------------------------------------------------------ came online (D17)

    @Test
    void theFirstPingOfAnOfflineRiderMarksItOnlineAfterTheFlushAndALiveRiderIsNotQueuedAgain() {
        UUID rider = newRider(false);
        PingResult first = store.ping(rider, LAT, LNG, null, null, null);
        PingResult second = store.ping(rider, LAT, LNG, null, null, null);
        assertThat(first.cameOnline()).isTrue();
        assertThat(second.cameOnline()).as("already in riders:last_seen").isFalse();
        assertThat(first.activeOrderIds()).isEmpty();

        presence.flushCameOnline();
        awaitPgOnline(rider, true);
        assertThat(jdbc.sql("SELECT last_seen_at IS NOT NULL FROM riders WHERE id = :id").param("id", rider)
                .query(Boolean.class).single()).isTrue();
    }

    @Test
    void fiveHundredRidersComingOnlineAtOnceAreFlushedWithABoundedNumberOfUpdates() throws Exception {
        int n = 500;
        List<UUID> riders = jdbc.sql("""
                        INSERT INTO users (id, role, name)
                        SELECT gen_random_uuid(), 'RIDER', 'Bulk rider' FROM generate_series(1, :n)
                        RETURNING id
                        """).param("n", n).query(UUID.class).list();
        jdbc.sql("""
                INSERT INTO riders (id, user_id, capacity, online)
                SELECT id, id, 2, false FROM users WHERE id = ANY(CAST(:ids AS uuid[]))
                """).param("ids", "{" + String.join(",", riders.stream().map(UUID::toString).toList()) + "}").update();
        long updatesBefore = presence.metrics().cameOnlineUpdates();

        ExecutorService pool = Executors.newFixedThreadPool(32);
        CountDownLatch start = new CountDownLatch(1);
        try {
            List<Future<Integer>> results = new ArrayList<>();
            for (UUID id : riders) {
                results.add(pool.submit(() -> {
                    start.await();
                    return ping(id, LAT, LNG).status();
                }));
            }
            start.countDown();
            for (Future<Integer> f : results) {
                assertThat(f.get(60, TimeUnit.SECONDS)).isEqualTo(202);
            }
        } finally {
            pool.shutdownNow();
        }
        presence.flushCameOnline();

        await().atMost(Duration.ofSeconds(20)).pollInterval(Duration.ofMillis(200)).untilAsserted(() ->
                assertThat(jdbc.sql("SELECT count(*) FROM riders WHERE online AND id = ANY(CAST(:ids AS uuid[]))")
                        .param("ids", "{" + String.join(",", riders.stream().map(UUID::toString).toList()) + "}")
                        .query(Long.class).single()).isEqualTo(n));
        long updates = presence.metrics().cameOnlineUpdates() - updatesBefore;
        assertThat(updates).as("UPDATE statements for %d riders (one per batch of <= %d, one flush per second)", n,
                properties.riders().batchSize()).isBetween(1L, 25L);
    }

    @Test
    void aDbFailureDuringTheFlushPutsTheIdsBackAndTheyAreFlushedLater() {
        UUID rider = newRider(false);
        String fn = "test_refuse_rider_update";
        jdbc.sql("CREATE OR REPLACE FUNCTION " + fn + "() RETURNS trigger LANGUAGE plpgsql AS "
                + "$$ BEGIN RAISE EXCEPTION 'test: riders update refused'; END $$").update();
        jdbc.sql("CREATE TRIGGER " + fn + " BEFORE UPDATE ON riders FOR EACH ROW WHEN (NEW.id = '" + rider
                + "'::uuid) EXECUTE FUNCTION " + fn + "()").update();
        try {
            long failuresBefore = presence.metrics().cameOnlineFlushFailures();
            assertThat(ping(rider, LAT, LNG).status()).as("the DB failure is not on the ping path").isEqualTo(202);

            await().atMost(Duration.ofSeconds(15)).pollInterval(Duration.ofMillis(100)).untilAsserted(() -> {
                presence.flushTick();
                assertThat(presence.metrics().cameOnlineFlushFailures()).isGreaterThan(failuresBefore);
            });
            // put back after every failed attempt (a background flusher may hold it for a few ms per second)
            await().atMost(Duration.ofSeconds(15)).pollInterval(Duration.ofMillis(50))
                    .untilAsserted(() -> assertThat(inCameOnline(rider)).isTrue());
            assertThat(pgOnline(rider)).isFalse();
        } finally {
            jdbc.sql("DROP TRIGGER IF EXISTS " + fn + " ON riders").update();
            jdbc.sql("DROP FUNCTION IF EXISTS " + fn + "()").update();
        }
        presence.flushCameOnline();
        awaitPgOnline(rider, true);
    }

    // ------------------------------------------------------------------ offline sweep

    @Test
    void aRiderSilentForLongerThanTheWindowIsSweptOfflineAndOneWithinItIsKept() {
        UUID silent = newRider(false);
        UUID recent = newRider(false);
        ping(silent, LAT, LNG);
        ping(recent, LAT, LNG);
        presence.flushCameOnline();
        awaitPgOnline(silent, true);
        awaitPgOnline(recent, true);

        makeStale(silent, offlineMs() + 1_000);
        makeStale(recent, offlineMs() - 5_000);
        presence.sweepOnce();

        assertThat(lastSeen(recent)).as("not silent long enough").isNotNull();
        assertThat(geo(recent)).isNotNull();
        assertThat(pgOnline(recent)).isTrue();

        assertThat(lastSeen(silent)).isNull();
        assertThat(geo(silent)).isNull();
        awaitPgOnline(silent, false);
        assertThat(hash(silent)).as("the last known position stays for support / tracking").containsKey("lat");

        // comes back: the next ping makes it live and online again
        assertThat(ping(silent, LAT, LNG).status()).isEqualTo(202);
        assertThat(geo(silent)).isNotNull();
        presence.flushCameOnline();
        awaitPgOnline(silent, true);
    }

    /**
     * The sweep script takes stale riders out of Redis atomically, so a ping racing it is either before it (fresh
     * score, not swept) or after it (re-added + came_online). Either way the ping is never lost: the rider ends
     * up live in Redis at the new position and online in Postgres.
     */
    @Test
    void aPingRacingTheSweeperIsNeverLost() throws Exception {
        UUID rider = newRider(false);
        ping(rider, LAT, LNG);
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            for (int round = 1; round <= 100; round++) {
                makeStale(rider, offlineMs() + 5_000);
                double lat = LAT + round * 1e-4;
                CountDownLatch start = new CountDownLatch(1);
                Future<Integer> pinged = pool.submit(() -> {
                    start.await();
                    return ping(rider, lat, LNG).status();
                });
                Future<?> swept = pool.submit(() -> {
                    start.await();
                    return presence.sweepOnce();
                });
                start.countDown();
                assertThat(pinged.get(10, TimeUnit.SECONDS)).isEqualTo(202);
                swept.get(10, TimeUnit.SECONDS);

                assertThat(lastSeen(rider)).as("round %d: liveness kept", round).isNotNull()
                        .isCloseTo((double) redisNowMs(), within(10_000.0));
                Point p = geo(rider);
                assertThat(p).as("round %d: still in GEO", round).isNotNull();
                assertThat(p.getY()).as("round %d: at the newest position", round).isCloseTo(lat, within(1e-5));
            }
        } finally {
            pool.shutdownNow();
        }
        presence.flushCameOnline();
        awaitPgOnline(rider, true);
    }

    @Test
    void riderWentOfflineIsLoggedOncePerActiveOrderInTheSweepTransaction() {
        UUID rider = newRider(false);
        UUID idle = newRider(false);
        ping(rider, LAT, LNG);
        ping(idle, LAT, LNG);
        // Online in Postgres BEFORE they go stale. Otherwise a came-online flush landing after the sweep would
        // mark them online again (see aRiderSweptBeforeItsCameOnlineEntryIsFlushedStaysOffline) and the
        // awaitPgOnline(false) below would depend on the flusher's timing.
        presence.flushCameOnline();
        awaitPgOnline(rider, true);
        awaitPgOnline(idle, true);
        UUID customer = insertUser(Role.CUSTOMER);
        UUID restaurant = insertRestaurant();
        UUID o1 = insertOrder(customer, restaurant, rider, "READY", UUID.randomUUID().toString());
        UUID o2 = insertOrder(customer, restaurant, rider, "PICKED_UP", UUID.randomUUID().toString());
        UUID missing = UUID.randomUUID(); // not an order (stale id): must not break the transaction
        redis.opsForSet().add(RedisKeys.riderOrders(rider), o1.toString(), o2.toString(), missing.toString(), "junk");

        long staleAt = redisNowMs() - offlineMs() - 2_000;
        redis.opsForZSet().add(RedisKeys.RIDERS_LAST_SEEN, rider.toString(), staleAt);
        makeStale(idle, offlineMs() + 2_000);
        presence.sweepOnce();

        awaitPgOnline(rider, false);
        awaitPgOnline(idle, false);
        await().atMost(Duration.ofSeconds(10)).untilAsserted(() -> {
            for (UUID order : List.of(o1, o2)) {
                List<Map<String, Object>> rows = jdbc.sql("""
                                SELECT actor_id, actor_role, from_status, to_status, payload::text AS payload
                                FROM order_events WHERE order_id = :id AND type = 'RIDER_WENT_OFFLINE'
                                """).param("id", order).query().listOfRows();
                assertThat(rows).as("order %s", order).hasSize(1);
                Map<String, Object> row = rows.get(0);
                assertThat(row.get("actor_id")).isNull();
                assertThat(row.get("actor_role")).isNull();
                assertThat(row.get("from_status")).isNull();
                JsonNode payload = jsonMapper.readTree((String) row.get("payload"));
                assertThat(names(payload)).containsExactlyInAnyOrder("rider_id", "last_seen_at", "offline_after_s",
                        "never_pinged", "detected_by");
                assertThat(payload.get("rider_id").asString()).isEqualTo(rider.toString());
                assertThat(payload.get("never_pinged").asBoolean()).as("it pinged (ts in its hash)").isFalse();
                assertThat(payload.get("detected_by").asString()).isEqualTo("SWEEPER");
                assertThat(payload.get("offline_after_s").asLong()).isEqualTo(offlineMs() / 1000);
                assertThat(Instant.parse(payload.get("last_seen_at").asString()).toEpochMilli()).isEqualTo(staleAt);
            }
        });
        assertThat(jdbc.sql("SELECT count(*) FROM order_events WHERE type = 'RIDER_WENT_OFFLINE' AND payload->>'rider_id' = :r")
                .param("r", idle.toString()).query(Long.class).single()).as("no active orders, no event").isZero();
        assertThat(jdbc.sql("SELECT count(*) FROM order_events WHERE type = 'RIDER_WENT_OFFLINE' AND payload->>'rider_id' = :r")
                .param("r", rider.toString()).query(Long.class).single()).isEqualTo(2);
    }

    // ------------------------------------------------------------------ reconcile

    @Test
    void reconcileFixesDriftBothWaysAndKeepsOfflineRidersDuringAGrace() {
        // online in Postgres, unknown to Redis (e.g. a failed sweep tx: its last_seen_at is from long ago)
        UUID pgOnlyRider = pgOnlyOnlineRider();
        UUID redisOnlyRider = newRider(false); // live in Redis, offline in Postgres (e.g. crash after SPOP)
        redis.opsForGeo().add(RedisKeys.RIDERS_GEO, new Point(LNG, LAT), redisOnlyRider.toString());
        redis.opsForZSet().add(RedisKeys.RIDERS_LAST_SEEN, redisOnlyRider.toString(), redisNowMs());
        UUID customer = insertUser(Role.CUSTOMER);
        UUID order = insertOrder(customer, insertRestaurant(), pgOnlyRider, "READY", UUID.randomUUID().toString());
        redis.opsForSet().add(RedisKeys.riderOrders(pgOnlyRider), order.toString());

        UUID keptDuringGrace = pgOnlyOnlineRider();
        // (the background reconcile may also run meanwhile, so the grace run is judged by its own result)
        ReconcileResult graceRun = presence.reconcileOnce(false);
        assertThat(graceRun.offlineDirectionSkipped()).isTrue();
        assertThat(graceRun.markedOffline()).as("grace: nobody marked offline").isZero();
        awaitPgOnline(redisOnlyRider, true); // the came-online direction runs during a grace

        ReconcileResult run = presence.reconcileOnce(true);
        assertThat(run.offlineDirectionSkipped()).isFalse();
        awaitPgOnline(pgOnlyRider, false);
        awaitPgOnline(keptDuringGrace, false);
        assertThat(pgOnline(redisOnlyRider)).isTrue();
        await().atMost(Duration.ofSeconds(10)).untilAsserted(() -> assertThat(jdbc.sql("""
                        SELECT payload->>'detected_by' FROM order_events
                        WHERE order_id = :id AND type = 'RIDER_WENT_OFFLINE'
                        """).param("id", order).query(String.class).list()).containsExactly("RECONCILE"));
    }

    /** Online in Postgres (last seen 10 minutes ago), absent from Redis. */
    private UUID pgOnlyOnlineRider() {
        UUID id = newRider(true);
        jdbc.sql("UPDATE riders SET last_seen_at = now() - interval '10 minutes' WHERE id = :id").param("id", id)
                .update();
        return id;
    }

    private long offlineEvents(UUID orderId) {
        return jdbc.sql("SELECT count(*) FROM order_events WHERE order_id = :id AND type = 'RIDER_WENT_OFFLINE'")
                .param("id", orderId).query(Long.class).single();
    }

    /** Backends of this database waiting on a heavyweight lock (row, transaction or advisory). */
    private long blockedOfflineUpdates() {
        return jdbc.sql("""
                        SELECT count(*) FROM pg_stat_activity
                        WHERE datname = current_database() AND wait_event_type = 'Lock' AND pid <> pg_backend_pid()
                        """).query(Long.class).single();
    }

    /**
     * BUG REVEALER (D17 "RIDER_WENT_OFFLINE once per active order"): the sweep and reconcile can both decide the
     * same rider went offline (sweep took it out of Redis, its transaction has not committed, reconcile reads the
     * committed {@code online = true} and finds the rider absent from Redis). Both write the event BEFORE their
     * conditional {@code UPDATE … AND online}, and only one of the UPDATEs changes the row, but both events
     * commit. Same thing with two app instances. Deterministic: a raw connection holds the rider row so both
     * transactions are parked on their riders UPDATE, then releases it.
     */
    @Test
    void aSweepAndAReconcileRacingForTheSameRiderLogRiderWentOfflineOnlyOnce() throws Exception {
        UUID rider = newRider(false);
        ping(rider, LAT, LNG);
        presence.flushCameOnline();
        awaitPgOnline(rider, true);
        // online for a long time (Postgres last_seen_at is written only when a rider comes online, not per ping)
        jdbc.sql("UPDATE riders SET last_seen_at = now() - interval '10 minutes' WHERE id = :id").param("id", rider)
                .update();
        UUID order = insertOrder(insertUser(Role.CUSTOMER), insertRestaurant(), rider, "PICKED_UP",
                UUID.randomUUID().toString());
        redis.opsForSet().add(RedisKeys.riderOrders(rider), order.toString());

        ExecutorService pool = Executors.newFixedThreadPool(2);
        try (Connection lock = DriverManager.getConnection(POSTGRES.getJdbcUrl(), POSTGRES.getUsername(),
                POSTGRES.getPassword())) {
            lock.setAutoCommit(false);
            try (PreparedStatement st = lock.prepareStatement("SELECT 1 FROM riders WHERE id = ? FOR UPDATE")) {
                st.setObject(1, rider);
                st.executeQuery().close();
            }
            Future<?> sweep;
            Future<?> reconcile;
            try {
                makeStale(rider, offlineMs() + 5_000);
                sweep = pool.submit(() -> presence.sweepOnce());
                await().atMost(Duration.ofSeconds(10)).pollInterval(Duration.ofMillis(20))
                        .until(() -> blockedOfflineUpdates() >= 1);
                assertThat(lastSeen(rider)).as("the sweep took the rider out of Redis").isNull();
                reconcile = pool.submit(() -> presence.reconcileOnce(true));
                await().atMost(Duration.ofSeconds(10)).pollInterval(Duration.ofMillis(20))
                        .until(() -> blockedOfflineUpdates() >= 2);
            } finally {
                lock.rollback(); // releases the row: both parked UPDATEs proceed
            }
            sweep.get(20, TimeUnit.SECONDS);
            reconcile.get(20, TimeUnit.SECONDS);
        } finally {
            pool.shutdownNow();
        }

        awaitPgOnline(rider, false);
        assertThat(offlineEvents(order)).as("one offline transition, one RIDER_WENT_OFFLINE for the order")
                .isEqualTo(1);
    }

    /**
     * BUG REVEALER (D17): a rider whose came-online entry is still queued when the sweeper takes it out of Redis
     * (flush delayed, e.g. by a DB outage longer than the offline window: its ids are put back every second)
     * is marked ONLINE by the next flush although it is absent from {@code riders:last_seen} and
     * {@code riders:geo}. Postgres then says online until the next reconcile (up to 60 s), and dispatch (step 5)
     * filters on {@code riders.online}.
     */
    @Test
    void aRiderSweptBeforeItsCameOnlineEntryIsFlushedStaysOffline() {
        UUID rider = newRider(false);
        // the state a ping leaves behind, as if its flush had been failing ever since: live, queued, offline in PG
        makeStale(rider, offlineMs() + 5_000);
        redis.opsForSet().add(RedisKeys.RIDERS_CAME_ONLINE, rider.toString());

        presence.sweepOnce();
        assertThat(lastSeen(rider)).as("swept").isNull();
        presence.flushCameOnline();

        assertThat(lastSeen(rider)).isNull();
        assertThat(pgOnline(rider)).as("a rider absent from riders:last_seen must not be flushed online").isFalse();
    }

    /**
     * QA finding 3 (eval vs reconcile): eval commits its riders online, THEN seeds Redis. A reconcile reading
     * Postgres then Redis in between must not flip them. Postgres {@code last_seen_at} is written only when a
     * rider comes online, so reconcile's offline UPDATE skips riders whose {@code last_seen_at} is within the
     * last offline window (DB clock). Deterministic: none of these riders is in Redis, so no other worker
     * decides differently; the kept ones are well inside the window for the whole test.
     */
    @Test
    void reconcileDoesNotMarkOfflineARiderThatCameOnlineWithinTheWindowButDoesAnOlderOne() {
        UUID fresh = newRider(true); // last_seen_at = now(): exactly what eval writes
        UUID insideWindow = newRider(true);
        setLastSeenAgo(insideWindow, offlineMs() / 2);
        UUID pastWindow = newRider(true);
        setLastSeenAgo(pastWindow, offlineMs() + 5_000);
        UUID longAgo = pgOnlyOnlineRider();
        UUID customer = insertUser(Role.CUSTOMER);
        UUID restaurant = insertRestaurant();
        UUID freshOrder = insertOrder(customer, restaurant, fresh, "PICKED_UP", UUID.randomUUID().toString());
        UUID oldOrder = insertOrder(customer, restaurant, pastWindow, "PICKED_UP", UUID.randomUUID().toString());
        redis.opsForSet().add(RedisKeys.riderOrders(fresh), freshOrder.toString());
        redis.opsForSet().add(RedisKeys.riderOrders(pastWindow), oldOrder.toString());

        ReconcileResult run = presence.reconcileOnce(true);

        assertThat(run.offlineDirectionSkipped()).isFalse();
        assertThat(pgOnline(fresh)).as("came online just now, Redis not seeded yet").isTrue();
        assertThat(pgOnline(insideWindow)).as("came online within the window").isTrue();
        awaitPgOnline(pastWindow, false);
        awaitPgOnline(longAgo, false);
        assertThat(offlineEvents(freshOrder)).isZero();
        await().atMost(Duration.ofSeconds(10)).untilAsserted(() -> assertThat(offlineEvents(oldOrder)).isEqualTo(1));

        // once Redis knows the fresh rider (the eval seed lands), the drift is gone in both directions
        redis.opsForZSet().add(RedisKeys.RIDERS_LAST_SEEN, fresh.toString(), redisNowMs());
        presence.reconcileOnce(true);
        assertThat(pgOnline(fresh)).isTrue();
    }

    private void setLastSeenAgo(UUID riderId, long agoMs) {
        jdbc.sql("UPDATE riders SET last_seen_at = now() - CAST(:ms AS bigint) * interval '1 millisecond' WHERE id = :id")
                .param("ms", agoMs).param("id", riderId).update();
    }

    /**
     * Reverse of the case above: an id already SPOPped by the flush when the sweeper takes the rider out of Redis
     * (sweep.lua cannot SREM it), or put back by a failed flush after that sweep. The rider is then queued but no
     * longer live; the flush marks it online and its post-commit liveness re-check marks it offline again.
     * State built directly: queued in {@code riders:came_online}, absent from {@code riders:last_seen}.
     */
    @Test
    void aQueuedRiderThatIsNoLongerLiveDoesNotStayOnlineAfterTheFlush() {
        UUID rider = newRider(false);
        redis.opsForSet().add(RedisKeys.RIDERS_CAME_ONLINE, rider.toString());
        assertThat(lastSeen(rider)).isNull();

        presence.flushCameOnline();

        // (a background flush may have popped it first: same code path, same end state)
        // last_seen_at is written only by the flush's markOnline (newRider(false) leaves it NULL) and the undo
        // does not touch it: NOT NULL + NOT online proves the flush ran AND its re-check flipped the rider back.
        await().atMost(Duration.ofSeconds(15)).pollInterval(Duration.ofMillis(100)).untilAsserted(() ->
                assertThat(jdbc.sql("SELECT last_seen_at IS NOT NULL AND NOT online FROM riders WHERE id = :id")
                        .param("id", rider).query(Boolean.class).single())
                        .as("flushed online, then flipped back offline").isTrue());
        assertThat(pgOnline(rider)).isFalse();
        assertThat(inCameOnline(rider)).isFalse();
    }

    /**
     * Lock compatibility behind the order → rider argument (D9): the offline transaction locks the riders' orders
     * {@code FOR KEY SHARE}, which does not conflict with the {@code FOR NO KEY UPDATE} a status change holds, so
     * a sweep completes (event row included: its FK check needs only KEY SHARE) while a status change is in
     * flight on the same order.
     */
    @Test
    void theOfflineTransactionDoesNotWaitOnAStatusChangeHoldingTheOrder() throws Exception {
        UUID rider = newRider(false);
        ping(rider, LAT, LNG);
        presence.flushCameOnline();
        awaitPgOnline(rider, true);
        UUID order = insertOrder(insertUser(Role.CUSTOMER), insertRestaurant(), rider, "PICKED_UP",
                UUID.randomUUID().toString());
        redis.opsForSet().add(RedisKeys.riderOrders(rider), order.toString());

        ExecutorService pool = Executors.newSingleThreadExecutor();
        try (Connection statusChange = DriverManager.getConnection(POSTGRES.getJdbcUrl(), POSTGRES.getUsername(),
                POSTGRES.getPassword())) {
            statusChange.setAutoCommit(false);
            try (PreparedStatement st = statusChange.prepareStatement(
                    "SELECT 1 FROM orders WHERE id = ? FOR NO KEY UPDATE")) {
                st.setObject(1, order);
                st.executeQuery().close();
            }
            try {
                makeStale(rider, offlineMs() + 5_000);
                Future<?> sweep = pool.submit(() -> presence.sweepOnce());
                sweep.get(10, TimeUnit.SECONDS); // would time out if the sweep waited for the order lock
                // still holding the order lock: whichever sweep (ours or a background one) took the rider is done
                await().atMost(Duration.ofSeconds(10)).pollInterval(Duration.ofMillis(100)).untilAsserted(() -> {
                    assertThat(pgOnline(rider)).isFalse();
                    assertThat(offlineEvents(order)).isEqualTo(1);
                });
            } finally {
                statusChange.rollback();
            }
        } finally {
            pool.shutdownNow();
        }
    }

    // ------------------------------------------------------------------ large stale sets (Lua unpack limit)

    /**
     * Review fix: sweep.lua passed every stale id to ONE {@code unpack()}, which fails at about 8000 elements
     * ("too many results to unpack"). The script now removes in chunks of 1000. Run directly with a LIMIT of
     * 9000 on private keys (deterministic: no background worker sees them).
     */
    @Test
    void theSweepScriptRemoves9000StaleMembersInOneCallWithoutHittingTheUnpackLimit() {
        String prefix = "test:sweep:" + UUID.randomUUID() + ":";
        String lastSeenKey = prefix + "last_seen";
        String geoKey = prefix + "geo";
        String cameOnlineKey = prefix + "came_online";
        int stale = 9_000;
        long now = redisNowMs();
        Set<ZSetOperations.TypedTuple<String>> scores = new HashSet<>();
        Map<String, Point> positions = new HashMap<>();
        List<String> staleIds = new ArrayList<>();
        for (int i = 0; i < stale; i++) {
            String id = UUID.randomUUID().toString();
            staleIds.add(id);
            scores.add(ZSetOperations.TypedTuple.of(id, (double) (now - offlineMs() - 10_000)));
            positions.put(id, new Point(LNG, LAT));
        }
        String fresh = UUID.randomUUID().toString();
        scores.add(ZSetOperations.TypedTuple.of(fresh, (double) now));
        try {
            redis.opsForZSet().add(lastSeenKey, scores);
            redis.opsForGeo().add(geoKey, positions);
            redis.opsForSet().add(cameOnlineKey, staleIds.toArray(String[]::new));

            @SuppressWarnings("rawtypes")
            List out = redis.execute(new DefaultRedisScript<>(classpath("lua/sweep.lua"), List.class),
                    List.of(lastSeenKey, geoKey, cameOnlineKey), Long.toString(offlineMs()), Integer.toString(stale),
                    prefix + "rider:");

            assertThat(out).as("redis now + (id, score, pinged, seeded_at) per swept member").hasSize(1 + 4 * stale);
            assertThat(redis.opsForZSet().size(lastSeenKey)).as("only the fresh member is left").isEqualTo(1);
            assertThat(redis.opsForZSet().score(lastSeenKey, fresh)).isNotNull();
            assertThat(redis.opsForZSet().size(geoKey)).isZero();
            assertThat(redis.opsForSet().size(cameOnlineKey)).isZero();
        } finally {
            redis.delete(List.of(lastSeenKey, geoKey, cameOnlineKey));
        }
    }

    /** 2500 stale riders (5 sweep rounds of 500) are all taken out of Redis by ONE sweep tick. */
    @Test
    void aSweepOf2500StaleRidersCompletesInOneTick() {
        int n = 2_500;
        long staleAt = redisNowMs() - offlineMs() - 10_000;
        List<String> ids = new ArrayList<>();
        for (int i = 0; i < n; i++) {
            ids.add(UUID.randomUUID().toString()); // no riders rows: the UPDATEs match nothing, cheap
        }
        List<Object> written = redis.executePipelined((RedisCallback<Object>) c -> {
            for (String id : ids) {
                byte[] member = id.getBytes(StandardCharsets.UTF_8);
                // GEO first: the background sweep may run between the two commands, and it finds riders by last_seen
                c.geoCommands().geoAdd(RedisKeys.RIDERS_GEO.getBytes(StandardCharsets.UTF_8), new Point(LNG, LAT), member);
                c.zSetCommands().zAdd(RedisKeys.RIDERS_LAST_SEEN.getBytes(StandardCharsets.UTF_8), staleAt, member);
            }
            return null;
        });
        // Checked on the write replies, not by reading back: the background sweep may already have taken some
        assertThat(written).as("one GEOADD and one ZADD reply per rider").hasSize(2 * n);
        assertThat(properties.riders().maxRoundsPerTick() * properties.riders().batchSize())
                .as("one tick can take them all").isGreaterThanOrEqualTo(n);

        presence.sweepOnce(); // one tick (a background sweep may take some first: same end state)

        assertThat(redis.opsForZSet().score(RedisKeys.RIDERS_LAST_SEEN, ids.toArray()))
                .as("none left in riders:last_seen after one tick").containsOnlyNulls();
        List<Point> geo = redis.opsForGeo().position(RedisKeys.RIDERS_GEO, ids.toArray(String[]::new));
        assertThat(geo).as("none left in riders:geo").containsOnlyNulls();
    }

    private static String classpath(String path) {
        try (var in = new ClassPathResource(path).getInputStream()) {
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        } catch (java.io.IOException e) {
            throw new IllegalStateException(e);
        }
    }

    // ------------------------------------------------------------------ eval riders

    @Test
    void evalRidersAreImmediatelyLiveInGeoAndOnlineAndTheirFirstPingIsAlwaysStored() {
        double nearLat = 51.5 + Math.random();
        double nearLng = -0.5 + Math.random();
        ApiResponse res = post("/api/eval/actors", null, "{\"riders\":4,\"restaurants\":1,\"customers\":1,"
                + "\"near\":{\"lat\":" + nearLat + ",\"lng\":" + nearLng + "},\"rider_capacity\":3}");
        assertThat(res.status()).as(res.raw()).isEqualTo(200);
        assertThat(names(res.body())).containsExactlyInAnyOrder("riders", "restaurants", "customers");
        List<UUID> ids = new ArrayList<>();
        for (JsonNode r : res.body().get("riders")) {
            assertThat(names(r)).containsExactlyInAnyOrder("id", "token", "capacity");
            ids.add(UUID.fromString(r.get("id").asString()));
        }

        long now = redisNowMs();
        for (UUID id : ids) {
            assertThat(pgOnline(id)).isTrue();
            Point p = geo(id);
            assertThat(p).isNotNull();
            assertThat(Geo.distanceMeters(nearLat, nearLng, p.getY(), p.getX())).isLessThanOrEqualTo(2_001);
            long pgLastSeen = jdbc.sql("SELECT floor(extract(epoch FROM last_seen_at) * 1000)::bigint FROM riders WHERE id = :id")
                    .param("id", id).query(Long.class).single();
            assertThat((double) pgLastSeen).as("Redis clock").isCloseTo((double) now, within(10_000.0));
            Map<Object, Object> h = hash(id);
            assertThat(h).containsKeys("lat", "lng").doesNotContainKey("ts");
            assertThat(h.get("seeded_at")).as("D19: the real seed instant, same as Postgres last_seen_at")
                    .isEqualTo(Long.toString(pgLastSeen));
            long neverPingedShift = properties.riders().neverPingedOfflineAfter().toMillis() - offlineMs();
            assertThat(lastSeen(id)).as("D19: liveness deadline shifted by never-pinged window - offline window")
                    .isEqualTo((double) (pgLastSeen + neverPingedShift));
            assertThat(inCameOnline(id)).as("already online in Postgres").isFalse();
            long neverPingedHashTtl = properties.riders().neverPingedOfflineAfter().plus(properties.dispatch().riderOffline())
                    .plus(properties.riders().sweepInterval()).plusMinutes(1).toMillis();
            assertThat(neverPingedHashTtl).as("default config: the never-pinged window decides the seeded TTL")
                    .isGreaterThan(properties.riders().riderHashTtl().toMillis());
            assertThat(redis.getExpire(RedisKeys.rider(id), TimeUnit.MILLISECONDS))
                    .as("seeded hash TTL outlives the never-pinged window")
                    .isGreaterThan(properties.riders().riderHashTtl().toMillis())
                    .isLessThanOrEqualTo(neverPingedHashTtl);
        }
        assertThat(store.nearest(nearLat, nearLng, 2_100, 100)).extracting(Nearby::riderId).containsAll(ids);

        UUID first = ids.get(0);
        ApiResponse ping = post(location(first), res.body().get("riders").get(0).get("token").asString(),
                "{\"lat\":" + nearLat + ",\"lng\":" + nearLng + ",\"ts\":1000}");
        assertThat(ping.status()).isEqualTo(202);
        assertThat(ping.body().get("stored").asBoolean()).as("whatever clock the grader uses").isTrue();
        // D19: the first ping makes it a pinged rider on the normal window
        assertThat(hash(first)).containsKey("ts").containsKey("seeded_at");
        assertThat(lastSeen(first)).as("the ping's Redis time replaced the shifted deadline")
                .isCloseTo((double) redisNowMs(), within(10_000.0))
                .isLessThanOrEqualTo((double) redisNowMs());
        assertThat(redis.getExpire(RedisKeys.rider(first), TimeUnit.MILLISECONDS)).as("ping TTL from now on")
                .isPositive().isLessThanOrEqualTo(properties.riders().riderHashTtl().toMillis());
    }

    /**
     * Review fix: the Redis seed runs AFTER the actors are committed. If it fails, the grader must still get the
     * 200 body with the tokens (a 503 would lose them while the rows exist). The riders are online in Postgres,
     * reconcile's quiet guard keeps them online (last_seen_at = the Redis TIME read before the insert), and their
     * first ping makes them live and dispatchable. The failure is injected by swapping EvalService's
     * LocationStore for a spy whose seed() throws: no new Spring context, restored in finally.
     */
    @Test
    void aSeedFailureAfterCommitStillReturnsTheActorsAndTheFirstPingMakesTheRidersLive() {
        Object eval = AopTestUtils.getUltimateTargetObject(evalService);
        LocationStore failingSeed = Mockito.spy(store);
        Mockito.doThrow(new RedisUnavailableException("seed", false, 1, new QueryTimeoutException("simulated")))
                .when(failingSeed).seed(Mockito.anyList(), Mockito.anyLong(), Mockito.anyInt());
        ListAppender<ILoggingEvent> logs = new ListAppender<>();
        logs.start();
        Logger evalLog = (Logger) LoggerFactory.getLogger(EvalService.class);
        evalLog.addAppender(logs);
        ApiResponse res;
        ReflectionTestUtils.setField(eval, "locationStore", failingSeed);
        try {
            res = post("/api/eval/actors", null, "{\"riders\":3,\"restaurants\":2,\"customers\":4,"
                    + "\"near\":{\"lat\":12.9716,\"lng\":77.5946},\"rider_capacity\":3}");
        } finally {
            ReflectionTestUtils.setField(eval, "locationStore", store);
            evalLog.detachAppender(logs);
        }
        Mockito.verify(failingSeed).seed(Mockito.anyList(), Mockito.anyLong(), Mockito.anyInt());

        // exact contract shape, as without the failure
        assertThat(res.status()).as(res.raw()).isEqualTo(200);
        JsonNode body = res.body();
        assertThat(names(body)).containsExactly("riders", "restaurants", "customers");
        assertThat(body.get("riders")).hasSize(3);
        assertThat(body.get("restaurants")).hasSize(2);
        assertThat(body.get("customers")).hasSize(4);
        for (JsonNode r : body.get("riders")) {
            assertThat(names(r)).containsExactlyInAnyOrder("id", "token", "capacity");
            assertThat(r.get("capacity").asInt()).isEqualTo(3);
            assertThat(r.get("token").asString()).isNotBlank();
        }
        for (String group : List.of("restaurants", "customers")) {
            for (JsonNode a : body.get(group)) {
                assertThat(names(a)).containsExactlyInAnyOrder("id", "token");
            }
        }
        assertThat(logs.list).filteredOn(e -> e.getFormattedMessage().startsWith("event=eval_seed_failed "))
                .singleElement().satisfies(e -> {
                    assertThat(e.getLevel()).isEqualTo(Level.WARN);
                    assertThat(e.getFormattedMessage()).contains("riders=3", "reason=RedisUnavailableException")
                            .doesNotContain(body.get("riders").get(0).get("token").asString());
                    assertThat(e.getThrowableProxy()).isNull();
                });

        List<UUID> ids = new ArrayList<>();
        body.get("riders").forEach(r -> ids.add(UUID.fromString(r.get("id").asString())));
        for (UUID id : ids) {
            assertThat(pgOnline(id)).as("committed online").isTrue();
            assertThat(lastSeen(id)).as("not seeded").isNull();
            assertThat(geo(id)).isNull();
        }

        // reconcile right now must NOT flip them: Postgres-online, absent from Redis, but last_seen_at is fresh
        presence.reconcileOnce(true);
        for (UUID id : ids) {
            assertThat(pgOnline(id)).as("quiet guard keeps %s online", id).isTrue();
        }

        // the first ping stores them and makes them live / dispatchable (a spot no other test uses)
        double pLat = -33.9 + Math.random() * 0.1;
        double pLng = 151.1 + Math.random() * 0.1;
        int i = 0;
        for (JsonNode r : body.get("riders")) {
            UUID id = UUID.fromString(r.get("id").asString());
            ApiResponse ping = post(location(id), r.get("token").asString(),
                    "{\"lat\":" + (pLat + i++ * 0.001) + ",\"lng\":" + pLng + "}");
            assertThat(ping.status()).as(ping.raw()).isEqualTo(202);
            assertThat(ping.body().get("stored").asBoolean()).isTrue();
            assertThat(lastSeen(id)).isNotNull();
            assertThat(geo(id)).isNotNull();
        }
        presence.flushCameOnline();
        presence.reconcileOnce(true);
        assertThat(store.nearest(pLat, pLng, 1_000, 100)).extracting(Nearby::riderId).containsAll(ids);
        for (UUID id : ids) {
            assertThat(pgOnline(id)).isTrue();
        }
    }

    // ------------------------------------------------------------------ metrics

    @Test
    void adminMetricsShowTheBreakerAndThePresenceCounters() {
        ApiResponse res = get("/api/admin/metrics", adminToken());

        assertThat(res.status()).as(res.raw()).isEqualTo(200);
        assertThat(names(res.body())).containsExactlyInAnyOrder("db_pool", "redis_breaker", "rider_presence", "dispatch");
        JsonNode b = res.body().get("redis_breaker");
        assertThat(names(b)).containsExactlyInAnyOrder("state", "consecutive_failures", "opens", "probes", "failures",
                "pings_shed", "calls_shed", "recovery_grace");
        assertThat(b.get("state").asString()).isIn("CLOSED", "OPEN", "HALF_OPEN");
        assertThat(b.get("recovery_grace").isBoolean()).isTrue();
        JsonNode p = res.body().get("rider_presence");
        assertThat(names(p)).containsExactlyInAnyOrder("came_online_flushed", "came_online_updates",
                "came_online_flush_failures", "swept_offline", "rider_went_offline_events", "reconcile_fixes");
        p.forEach(v -> assertThat(v.isIntegralNumber()).isTrue());
        assertErrorEnvelope(get("/api/admin/metrics", tokenFor(UUID.randomUUID(), Role.RIDER)), 403, "FORBIDDEN");
    }
}
