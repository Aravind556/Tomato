package com.tomato.live.riders;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import com.tomato.live.common.config.AppProperties;
import com.tomato.live.common.config.RedisKeys;
import com.tomato.live.common.redis.RedisCircuitBreaker;
import com.tomato.live.common.security.Role;
import com.tomato.live.riders.repository.LocationStore;
import com.tomato.live.riders.service.RiderPresenceService;
import com.tomato.live.testsupport.IntegrationTestBase;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.geo.Point;
import org.springframework.data.redis.core.RedisCallback;

/**
 * Helpers for the step-4 rider ITs. Adds NO Spring configuration (same cached context as every other IT), so
 * the scheduled presence workers run in the background during these tests: assertions are on end states
 * (Awaitility), never on which worker did the work.
 */
public abstract class RidersITBase extends IntegrationTestBase {

    @Autowired
    protected RiderPresenceService presence;

    @Autowired
    protected RedisCircuitBreaker breaker;

    @Autowired
    protected LocationStore store;

    @Autowired
    protected AppProperties properties;

    protected String location(UUID riderId) {
        return "/api/riders/" + riderId + "/location";
    }

    /** POST a raw JSON body as the rider itself. */
    protected ApiResponse ping(UUID riderId, String json) {
        return post(location(riderId), tokenFor(riderId, Role.RIDER), json);
    }

    protected ApiResponse ping(UUID riderId, double lat, double lng) {
        return ping(riderId, "{\"lat\":" + lat + ",\"lng\":" + lng + "}");
    }

    protected ApiResponse ping(UUID riderId, double lat, double lng, long tsMs) {
        return ping(riderId, "{\"lat\":" + lat + ",\"lng\":" + lng + ",\"ts\":" + tsMs + "}");
    }

    /** A rider row (id = user id) that Redis knows nothing about. */
    protected UUID newRider(boolean online) {
        UUID id = insertUser(Role.RIDER);
        jdbc.sql("""
                        INSERT INTO riders (id, user_id, capacity, online, last_seen_at)
                        VALUES (:id, :id, 2, :online, CASE WHEN :online THEN now() END)
                        """)
                .param("id", id).param("online", online).update();
        return id;
    }

    protected Boolean pgOnline(UUID riderId) {
        return jdbc.sql("SELECT online FROM riders WHERE id = :id").param("id", riderId).query(Boolean.class).single();
    }

    protected void awaitPgOnline(UUID riderId, boolean online) {
        await().atMost(Duration.ofSeconds(15)).pollInterval(Duration.ofMillis(100))
                .untilAsserted(() -> assertThat(pgOnline(riderId)).as("riders.online of %s", riderId).isEqualTo(online));
    }

    /** Redis server time, epoch ms (the liveness clock). Straight on the template, not through the breaker. */
    protected long redisNowMs() {
        return redis.execute((RedisCallback<Long>) c -> c.serverCommands().time(TimeUnit.MILLISECONDS));
    }

    /** Pretends the rider's last ping was {@code ageMs} ago on the Redis clock. */
    protected void makeStale(UUID riderId, long ageMs) {
        redis.opsForZSet().add(RedisKeys.RIDERS_LAST_SEEN, riderId.toString(), redisNowMs() - ageMs);
    }

    protected Double lastSeen(UUID riderId) {
        return redis.opsForZSet().score(RedisKeys.RIDERS_LAST_SEEN, riderId.toString());
    }

    protected Point geo(UUID riderId) {
        List<Point> pos = redis.opsForGeo().position(RedisKeys.RIDERS_GEO, riderId.toString());
        return pos == null || pos.isEmpty() ? null : pos.get(0);
    }

    protected Map<Object, Object> hash(UUID riderId) {
        return redis.opsForHash().entries(RedisKeys.rider(riderId));
    }

    protected boolean inCameOnline(UUID riderId) {
        return Boolean.TRUE.equals(redis.opsForSet().isMember(RedisKeys.RIDERS_CAME_ONLINE, riderId.toString()));
    }

    /** Waits until the shared breaker is CLOSED (a previous test may have opened it). */
    protected void awaitBreakerClosed() {
        await().atMost(Duration.ofSeconds(30)).pollInterval(Duration.ofMillis(200)).until(() -> {
            try {
                store.redisNowMillis(); // goes through the breaker: lets a half-open probe close it
            } catch (RuntimeException ignored) {
                // still open
            }
            return breaker.state() == RedisCircuitBreaker.State.CLOSED;
        });
    }
}
