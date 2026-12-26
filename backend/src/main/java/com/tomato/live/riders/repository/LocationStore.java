package com.tomato.live.riders.repository;

import com.tomato.live.common.config.AppProperties;
import com.tomato.live.common.config.RedisKeys;
import com.tomato.live.common.geo.Geo;
import com.tomato.live.common.ratelimit.RateLimitDecision;
import com.tomato.live.common.redis.RedisCircuitBreaker;
import com.tomato.live.common.redis.RedisScripts;
import com.tomato.live.common.redis.RedisUnavailableException;
import com.tomato.live.riders.service.SpeedModel;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Properties;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.domain.Range;
import org.springframework.data.geo.Distance;
import org.springframework.data.geo.GeoResult;
import org.springframework.data.geo.GeoResults;
import org.springframework.data.geo.Metrics;
import org.springframework.data.geo.Point;
import org.springframework.data.redis.connection.RedisConnection;
import org.springframework.data.redis.connection.RedisGeoCommands.GeoLocation;
import org.springframework.data.redis.connection.RedisGeoCommands.GeoSearchCommandArgs;
import org.springframework.data.redis.core.RedisCallback;
import org.springframework.data.redis.connection.stream.MapRecord;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.data.redis.core.script.RedisScript;
import org.springframework.data.redis.domain.geo.GeoReference;
import org.springframework.stereotype.Component;

/**
 * Redis side of rider locations and presence (CONTEXT.md §6 {@code LocationStore}). Every call goes through
 * the {@link RedisCircuitBreaker}, so a hung Redis costs at most one command timeout per call while CLOSED and
 * nothing while OPEN ({@link RedisUnavailableException} → 503). Key names come only from {@link RedisKeys} and
 * are passed to the scripts as KEYS (sweep.lua gets the {@code rider:{id}} prefix as ARGV, derived from
 * {@link RedisKeys#rider}). Never touches Postgres.
 * <p>
 * {@code riders:last_seen} scores (D19): for a rider that has pinged, the Redis time of its last ping; for an
 * eval-seeded rider that has never pinged, a shifted liveness deadline (see {@link #seed}), NOT a last-seen
 * time. Read the score only for liveness (membership, sweep order); for a last-seen time use the sweep result
 * ({@link SweptRider#lastSeenMs}), which reports the seed time for never-pinged riders. "Has pinged" is
 * {@code ts} present in {@code rider:{id}} (only ping.lua writes it).
 */
@Component // not @Repository: no JPA exception-translation proxy around Redis calls
public class LocationStore {

    private static final Logger log = LoggerFactory.getLogger(LocationStore.class);

    /**
     * Result of one ping. {@code redisNowMs} is the liveness timestamp written to {@code riders:last_seen}. When
     * {@code rateLimit} is not allowed, the ping was refused and nothing was written.
     */
    public record PingResult(boolean stored, long redisNowMs, boolean cameOnline, List<UUID> activeOrderIds,
                             RateLimitDecision rateLimit) {
    }

    /**
     * A rider removed by the sweep. {@code lastSeenMs} is truthful (Redis clock, epoch ms): the last ping, or, for
     * a rider that never pinged ({@code neverPinged}, D19), its eval seed time, never the shifted deadline score;
     * null only if Redis held an unparseable value (the payload then says {@code last_seen_at: null}).
     */
    public record SweptRider(UUID riderId, Long lastSeenMs, boolean neverPinged) {

        /**
         * Builds the result of one swept member from what {@code sweep.lua} read atomically: the
         * {@code riders:last_seen} score, whether {@code rider:{id}} has {@code ts} (only a ping writes it) and
         * its {@code seeded_at} (only the eval seed writes it). Never pinged = seeded and no {@code ts}: its score
         * is the shifted deadline, so {@code seeded_at} is reported. Anything else (pinged, or neither field,
         * e.g. an expired hash) reports the score, which ping.lua sets to the Redis time of the ping.
         */
        static SweptRider of(UUID riderId, Long scoreMs, boolean pinged, Long seededAtMs) {
            boolean neverPinged = !pinged && seededAtMs != null;
            return new SweptRider(riderId, neverPinged ? seededAtMs : scoreMs, neverPinged);
        }
    }

    /** Nearest-rider search hit. */
    public record Nearby(UUID riderId, double distanceM) {
    }

    /** A new eval rider to seed. */
    public record Seed(UUID riderId, double lat, double lng) {
    }

    @SuppressWarnings("rawtypes")
    private static final RedisScript<List> PING = RedisScripts.list("lua/token_bucket.lua", "lua/ping.lua");
    @SuppressWarnings("rawtypes")
    private static final RedisScript<List> SWEEP = RedisScripts.list("lua/sweep.lua");
    private static final RedisScript<Long> SEED = new DefaultRedisScript<>(
            RedisScripts.read("lua/seed_riders.lua"), Long.class);

    private final StringRedisTemplate redis;
    private final RedisCircuitBreaker breaker;
    // constant ping.lua / seed_riders.lua ARGV, formatted once (not per ping)
    private final String alpha;
    private final String minMps;
    private final String maxMps;
    private final String defaultMps;
    private final String maxGapMs;
    private final String maxSkewMs;
    private final String hashTtlMs;
    private final String trailTtlMs;
    private final AppProperties.RateLimit rateLimit;
    private final String pingRate; // "0" = not limited
    private final String pingBurst;
    // seed_riders.lua (D19): never-pinged deadline shift of the riders:last_seen score, and the seeded hash TTL
    private final long neverPingedShiftMs;
    private final String seedHashTtlMs;
    // sweep.lua reads rider:{id} for ids it only learns inside the script
    private final String riderHashPrefix;

    /** Hash field of {@code rider:{id}} written only by real pings: its presence means "has pinged" (D19). */
    static final String PINGED_FIELD = "ts";

    /** Extra life of a seeded rider hash beyond the latest moment the sweep can take it (it must not expire first). */
    static final Duration SEED_HASH_TTL_MARGIN = Duration.ofMinutes(1);

    public LocationStore(StringRedisTemplate redis, RedisCircuitBreaker breaker, AppProperties properties) {
        this.redis = redis;
        this.breaker = breaker;
        SpeedModel speed = SpeedModel.of(properties.riders());
        this.alpha = plain(speed.alpha());
        this.minMps = plain(speed.minMps());
        this.maxMps = plain(speed.maxMps());
        this.defaultMps = plain(speed.defaultMps());
        this.maxGapMs = Long.toString(properties.dispatch().riderOffline().toMillis());
        this.maxSkewMs = Long.toString(properties.riders().maxClockSkew().toMillis());
        this.hashTtlMs = Long.toString(properties.riders().riderHashTtl().toMillis());
        this.trailTtlMs = Long.toString(properties.tracking().trailTtl().toMillis());
        this.rateLimit = properties.rateLimit();
        this.pingRate = rateLimit.enabled() ? plain(rateLimit.pingsPerSecond()) : "0";
        this.pingBurst = Integer.toString(rateLimit.pingsBurst());
        Duration neverPinged = properties.riders().neverPingedOfflineAfter();
        this.neverPingedShiftMs = neverPinged.minus(properties.dispatch().riderOffline()).toMillis();
        this.seedHashTtlMs = Long.toString(seedHashTtl(properties.riders().riderHashTtl(), neverPinged,
                properties.dispatch().riderOffline(), properties.riders().sweepInterval()).toMillis());
        this.riderHashPrefix = riderHashPrefix();
    }

    /**
     * TTL of a seeded (never-pinged) rider hash. The sweep reads {@code seeded_at} from it, so it must outlive the
     * latest sweep of that rider: the never-pinged window, plus one offline window (the D18 recovery grace can hold
     * the sweep back that long), plus one sweep tick, plus a margin. Otherwise the sweep would find neither
     * {@code ts} nor {@code seeded_at} and report the shifted deadline as a ping time.
     */
    static Duration seedHashTtl(Duration riderHashTtl, Duration neverPingedOfflineAfter, Duration offlineWindow,
                                Duration sweepInterval) {
        Duration neverPinged = neverPingedOfflineAfter.plus(offlineWindow).plus(sweepInterval)
                .plus(SEED_HASH_TTL_MARGIN);
        return neverPinged.compareTo(riderHashTtl) > 0 ? neverPinged : riderHashTtl;
    }

    /** {@code rider:{id}} without the id, derived from {@link RedisKeys#rider} (key names stay defined there). */
    private static String riderHashPrefix() {
        UUID probe = new UUID(0L, 0L);
        String key = RedisKeys.rider(probe);
        String id = probe.toString();
        if (!key.endsWith(id)) {
            throw new IllegalStateException("RedisKeys.rider(id) must end with the id, got " + key);
        }
        return key.substring(0, key.length() - id.length());
    }

    // ------------------------------------------------------------------ hot path

    /**
     * One ping, one round trip ({@code lua/ping.lua}). {@code heading}, {@code speedMps}, {@code tsMs} may be
     * null. The EWMA parameters ({@link SpeedModel#of} of {@code app.riders.*}) and the {@code rider:{id}} TTL
     * are passed as constant ARGV. Returns the rider's active order ids (empty until dispatch, step 5).
     */
    public PingResult ping(UUID riderId, double lat, double lng, Double heading, Double speedMps, Long tsMs) {
        List<String> keys = List.of(RedisKeys.RIDERS_GEO, RedisKeys.RIDERS_LAST_SEEN, RedisKeys.rider(riderId),
                RedisKeys.riderOrders(riderId), RedisKeys.RIDERS_CAME_ONLINE,
                RedisKeys.rateLimit(RedisKeys.RATE_LIMIT_PINGS, riderId.toString()));
        Object[] args = {riderId.toString(), plain(lat), plain(lng),
                heading == null ? "" : plain(heading), speedMps == null ? "" : plain(speedMps),
                tsMs == null ? "" : Long.toString(tsMs),
                alpha, minMps, maxMps, defaultMps, maxGapMs, maxSkewMs, hashTtlMs, RedisKeys.orderChannelPrefix(),
                RedisKeys.ORDER_TRAIL_SUFFIX, Long.toString(RedisKeys.ORDER_TRAIL_MAXLEN), trailTtlMs, pingRate,
                pingBurst};
        List<?> out = breaker.call("ping", () -> redis.execute(PING, keys, args));
        List<UUID> orders = new ArrayList<>();
        for (int i = 6; i < out.size(); i++) {
            UUID orderId = uuidOrNull(out.get(i));
            if (orderId != null) {
                orders.add(orderId);
            }
        }
        return new PingResult(asLong(out.get(0)) == 1, asLong(out.get(1)), asLong(out.get(2)) == 1, orders,
                rateLimit.enabled()
                        ? new RateLimitDecision(asLong(out.get(3)) == 1, rateLimit.pingsBurst(), asLong(out.get(4)),
                                asLong(out.get(5)))
                        : RateLimitDecision.UNLIMITED);
    }

    /**
     * The rider's last stored position ({@code rider:{id}}: lat, lng, heading, ts, speed_ewma), for the tracking
     * snapshot (step 6). Empty when the hash is missing or has no position. {@code speedMps} is the EWMA (null
     * before the first speed sample), {@code tsMs} is null for an eval-seeded rider that never pinged.
     */
    public record RiderPosition(double lat, double lng, Double heading, Double speedMps, Long tsMs) {
    }

    public Optional<RiderPosition> riderPosition(UUID riderId) {
        List<Object> v = breaker.call("rider_position", () -> redis.opsForHash()
                .multiGet(RedisKeys.rider(riderId), List.of("lat", "lng", "heading", "speed_ewma", "ts")));
        Double lat = doubleOrNull(v.get(0));
        Double lng = doubleOrNull(v.get(1));
        if (lat == null || lng == null) {
            return Optional.empty();
        }
        Long ts = doubleOrNull(v.get(4)) == null ? null : doubleOrNull(v.get(4)).longValue();
        return Optional.of(new RiderPosition(lat, lng, doubleOrNull(v.get(2)), doubleOrNull(v.get(3)), ts));
    }

    /** One point of {@code order:{id}:trail}; {@code atMs} is the Redis time at which it was stored. */
    public record TrailPoint(double lat, double lng, long atMs) {
    }

    /** The order's trail since {@code sinceMs}, oldest first (delay classification, step 10). */
    public List<TrailPoint> trail(UUID orderId, long sinceMs) {
        List<MapRecord<String, Object, Object>> records = breaker.call("trail", () -> redis.opsForStream().range(
                RedisKeys.orderTrail(orderId),
                Range.from(Range.Bound.inclusive(Long.toString(sinceMs))).to(Range.Bound.unbounded())));
        List<TrailPoint> points = new ArrayList<>();
        for (MapRecord<String, Object, Object> r : records == null ? List.<MapRecord<String, Object, Object>>of()
                : records) {
            Double lat = doubleOrNull(r.getValue().get("lat"));
            Double lng = doubleOrNull(r.getValue().get("lng"));
            if (lat != null && lng != null) {
                points.add(new TrailPoint(lat, lng, r.getId().getTimestamp()));
            }
        }
        return points;
    }

    private static Double doubleOrNull(Object value) {
        if (value == null) {
            return null;
        }
        try {
            double d = Double.parseDouble(value.toString());
            return Double.isFinite(d) ? d : null;
        } catch (NumberFormatException e) {
            return null;
        }
    }

    // ------------------------------------------------------------------ dispatch support (step 5)

    /** Members per GEOPOS call. */
    private static final int POSITIONS_CHUNK = 1_000;

    /** GEO positions of the given riders; a rider without one is left out (surge supply, step 7). */
    public List<Geo.Point> positions(List<UUID> riderIds) {
        List<Geo.Point> found = new ArrayList<>(riderIds.size());
        for (int from = 0; from < riderIds.size(); from += POSITIONS_CHUNK) {
            String[] members = riderIds.subList(from, Math.min(from + POSITIONS_CHUNK, riderIds.size())).stream()
                    .map(UUID::toString).toArray(String[]::new);
            breaker.call("positions", () -> redis.opsForGeo().position(RedisKeys.RIDERS_GEO, members)).stream()
                    .filter(Objects::nonNull).forEach(p -> found.add(new Geo.Point(p.getY(), p.getX())));
        }
        return found;
    }

    /**
     * Nearest riders in {@code riders:geo}: GEOSEARCH FROMLONLAT BYRADIUS ASC COUNT WITHDIST, closest first.
     * Positions only: callers filter by Postgres presence and capacity (a ghost from a stale token may be here).
     */
    public List<Nearby> nearest(double lat, double lng, double radiusM, int limit) {
        GeoResults<GeoLocation<String>> results = breaker.call("nearest", () -> redis.opsForGeo().search(
                RedisKeys.RIDERS_GEO,
                GeoReference.fromCoordinate(new Point(lng, lat)), // Point(x = lng, y = lat)
                new Distance(radiusM / 1000.0, Metrics.KILOMETERS),
                GeoSearchCommandArgs.newGeoSearchArgs().includeDistance().sortAscending().limit(limit)));
        List<Nearby> out = new ArrayList<>();
        if (results == null) {
            return out;
        }
        for (GeoResult<GeoLocation<String>> r : results) {
            UUID id = uuidOrNull(r.getContent().getName());
            if (id != null) {
                out.add(new Nearby(id, r.getDistance().in(Metrics.KILOMETERS).getValue() * 1000.0));
            }
        }
        return out;
    }

    /**
     * D19(b): which of {@code riderIds} have really pinged ({@code ts} present in {@code rider:{id}}; only ping.lua
     * writes it, the eval seed does not). One pipelined round trip of HEXISTS.
     */
    public Set<UUID> pinged(List<UUID> riderIds) {
        Set<UUID> pinged = new HashSet<>();
        if (riderIds.isEmpty()) {
            return pinged;
        }
        byte[] field = PINGED_FIELD.getBytes(StandardCharsets.UTF_8);
        List<Object> flags = breaker.call("rider_pinged", () -> redis.executePipelined((RedisCallback<Object>) c -> {
            for (UUID id : riderIds) {
                c.hashCommands().hExists(RedisKeys.rider(id).getBytes(StandardCharsets.UTF_8), field);
            }
            return null;
        }));
        for (int i = 0; i < riderIds.size(); i++) {
            if (Boolean.TRUE.equals(flags.get(i))) {
                pinged.add(riderIds.get(i));
            }
        }
        return pinged;
    }

    /** SADD {@code rider:{id}:orders} (the rider accepted the order; read by pings and the offline sweep). */
    public void addActiveOrder(UUID riderId, UUID orderId) {
        breaker.run("rider_orders_add",
                () -> redis.opsForSet().add(RedisKeys.riderOrders(riderId), orderId.toString()));
    }

    /** SREM {@code rider:{id}:orders} (delivered, or cancelled after assignment). */
    public void removeActiveOrder(UUID riderId, UUID orderId) {
        breaker.run("rider_orders_remove",
                () -> redis.opsForSet().remove(RedisKeys.riderOrders(riderId), orderId.toString()));
    }

    /** What one {@link #repairActiveOrders} call changed. */
    public record OrdersRepair(long added, long removed) {
    }

    /**
     * Repair of {@code rider:{id}:orders} (dispatch maintenance): SADD the missing and SREM the stale members, all in
     * ONE pipelined round trip. Returns how many members really changed (SADD / SREM replies), so a member another
     * writer fixed meanwhile is not counted.
     */
    public OrdersRepair repairActiveOrders(Map<UUID, List<UUID>> missing, Map<UUID, List<UUID>> stale) {
        if (missing.isEmpty() && stale.isEmpty()) {
            return new OrdersRepair(0, 0);
        }
        List<Object> replies = breaker.call("rider_orders_repair",
                () -> redis.executePipelined((RedisCallback<Object>) c -> {
                    missing.forEach((rider, orders) -> c.setCommands().sAdd(
                            RedisKeys.riderOrders(rider).getBytes(StandardCharsets.UTF_8), bytes(orders)));
                    stale.forEach((rider, orders) -> c.setCommands().sRem(
                            RedisKeys.riderOrders(rider).getBytes(StandardCharsets.UTF_8), bytes(orders)));
                    return null;
                }));
        long added = 0;
        long removed = 0;
        for (int i = 0; i < replies.size(); i++) {
            long n = replies.get(i) instanceof Number num ? num.longValue() : 0;
            if (i < missing.size()) {
                added += n;
            } else {
                removed += n;
            }
        }
        return new OrdersRepair(added, removed);
    }

    private static byte[][] bytes(List<UUID> ids) {
        byte[][] out = new byte[ids.size()][];
        for (int i = 0; i < ids.size(); i++) {
            out[i] = ids.get(i).toString().getBytes(StandardCharsets.UTF_8);
        }
        return out;
    }

    // ------------------------------------------------------------------ presence (D17)

    /** SPOP up to {@code count} ids from {@code riders:came_online} (atomic: each id goes to one flusher). */
    public List<String> popCameOnline(int count) {
        List<String> popped = breaker.call("came_online_pop",
                () -> redis.opsForSet().pop(RedisKeys.RIDERS_CAME_ONLINE, count));
        return popped == null ? List.of() : popped;
    }

    /** Puts ids back into {@code riders:came_online} (their Postgres flush failed). */
    public void requeueCameOnline(Collection<String> ids) {
        if (!ids.isEmpty()) {
            breaker.run("came_online_requeue",
                    () -> redis.opsForSet().add(RedisKeys.RIDERS_CAME_ONLINE, ids.toArray(String[]::new)));
        }
    }

    /**
     * Atomically takes up to {@code limit} riders silent for longer than {@code offlineAfterMs} (Redis clock) out
     * of {@code riders:last_seen}, {@code riders:geo} and {@code riders:came_online} ({@code lua/sweep.lua}).
     * A never-pinged eval rider's score is a shifted deadline (D19, see seed_riders.lua), so it is selected only
     * once it has been silent for {@code never-pinged-offline-after} since seeding, with no special case here.
     * Unparseable members are removed too and dropped from the result.
     */
    public List<SweptRider> sweep(long offlineAfterMs, int limit) {
        List<?> out = breaker.call("sweep", () -> redis.execute(SWEEP,
                List.of(RedisKeys.RIDERS_LAST_SEEN, RedisKeys.RIDERS_GEO, RedisKeys.RIDERS_CAME_ONLINE),
                Long.toString(offlineAfterMs), Integer.toString(limit), riderHashPrefix));
        List<SweptRider> swept = new ArrayList<>();
        for (int i = 1; i + 3 < out.size(); i += 4) {
            UUID id = uuidOrNull(out.get(i));
            if (id != null) {
                // Parsed defensively: the batch is already out of Redis, so one bad value must not lose it.
                Long scoreMs = longOrNull(out.get(i + 1));
                Long seededAtMs = longOrNull(out.get(i + 3));
                swept.add(SweptRider.of(id, scoreMs, asLong(out.get(i + 2)) == 1,
                        seededAtMs));
            }
        }
        return swept;
    }

    /** Every member of {@code riders:last_seen} (the riders Redis considers online). */
    public Set<UUID> liveRiderIds() {
        Set<String> members = breaker.call("live_riders",
                () -> redis.opsForZSet().range(RedisKeys.RIDERS_LAST_SEEN, 0, -1));
        Set<UUID> ids = new HashSet<>();
        if (members != null) {
            for (String m : members) {
                UUID id = uuidOrNull(m);
                if (id != null) {
                    ids.add(id);
                }
            }
        }
        return ids;
    }

    /** The subset of {@code riderIds} present in {@code riders:last_seen} right now (ZMSCORE). */
    public List<UUID> stillLive(List<UUID> riderIds) {
        if (riderIds.isEmpty()) {
            return List.of();
        }
        List<Double> scores = breaker.call("still_live", () -> redis.opsForZSet().score(RedisKeys.RIDERS_LAST_SEEN,
                riderIds.stream().map(UUID::toString).toArray()));
        List<UUID> live = new ArrayList<>();
        for (int i = 0; i < riderIds.size(); i++) {
            if (scores != null && scores.get(i) != null) {
                live.add(riderIds.get(i));
            }
        }
        return live;
    }

    /** SADD ids to {@code riders:came_online} (a rider re-appeared while its offline flag was being written). */
    public void markCameOnline(Collection<UUID> riderIds) {
        if (!riderIds.isEmpty()) {
            breaker.run("came_online_add", () -> redis.opsForSet().add(RedisKeys.RIDERS_CAME_ONLINE,
                    riderIds.stream().map(UUID::toString).toArray(String[]::new)));
        }
    }

    /** Active order ids per rider ({@code rider:{id}:orders}), one pipelined round trip. */
    public Map<UUID, List<UUID>> activeOrders(List<UUID> riderIds) {
        Map<UUID, List<UUID>> byRider = new LinkedHashMap<>();
        if (riderIds.isEmpty()) {
            return byRider;
        }
        List<Object> sets = breaker.call("rider_orders", () -> redis.executePipelined((RedisCallback<Object>) c -> {
            for (UUID id : riderIds) {
                c.setCommands().sMembers(RedisKeys.riderOrders(id).getBytes(StandardCharsets.UTF_8));
            }
            return null;
        }));
        for (int i = 0; i < riderIds.size(); i++) {
            List<UUID> orders = new ArrayList<>();
            if (sets.get(i) instanceof Collection<?> members) {
                for (Object m : members) {
                    UUID orderId = uuidOrNull(m);
                    if (orderId != null) {
                        orders.add(orderId);
                    }
                }
            }
            if (!orders.isEmpty()) {
                orders.sort(null);
                byRider.put(riderIds.get(i), orders);
            }
        }
        return byRider;
    }

    /** Redis {@code run_id} (changes when Redis restarts). */
    public String runId() {
        return breaker.call("run_id", () -> redis.execute((RedisCallback<String>) c -> {
            Properties info = c.serverCommands().info("server");
            return info == null ? null : info.getProperty("run_id");
        }));
    }

    /** Redis server time in epoch millis (the liveness clock). */
    public long redisNowMillis() {
        Long now = breaker.call("time",
                () -> redis.execute((RedisCallback<Long>) (RedisConnection c) -> c.serverCommands().time(TimeUnit.MILLISECONDS)));
        return Objects.requireNonNull(now, "Redis TIME returned nothing");
    }

    /**
     * Seeds new eval riders like a first ping ({@code lua/seed_riders.lua}): GEO, hash lat / lng /
     * {@code seeded_at = seededAtMs} (Redis clock, no {@code ts}: "never pinged"), and a {@code riders:last_seen}
     * entry. D19: the score is {@code seededAtMs + (never-pinged-offline-after - offline window)}, so the rider
     * stays live for {@code never-pinged-offline-after} unless it pings (a ping resets the score to now, after
     * which the normal window applies). The hash TTL ({@link #seedHashTtl}) outlives the latest
     * possible sweep of the rider, recovery grace included. One round trip per chunk.
     */
    public void seed(List<Seed> riders, long seededAtMs, int chunkSize) {
        String score = Long.toString(seededAtMs + neverPingedShiftMs);
        for (int from = 0; from < riders.size(); from += chunkSize) {
            List<Seed> chunk = riders.subList(from, Math.min(riders.size(), from + chunkSize));
            List<String> keys = new ArrayList<>(chunk.size() + 2);
            keys.add(RedisKeys.RIDERS_GEO);
            keys.add(RedisKeys.RIDERS_LAST_SEEN);
            List<String> args = new ArrayList<>(chunk.size() * 3 + 3);
            args.add(Long.toString(seededAtMs));
            args.add(score);
            args.add(seedHashTtlMs);
            for (Seed s : chunk) {
                keys.add(RedisKeys.rider(s.riderId()));
                args.add(s.riderId().toString());
                args.add(plain(s.lat()));
                args.add(plain(s.lng()));
            }
            breaker.call("seed", () -> redis.execute(SEED, keys, args.toArray()));
        }
    }

    // ------------------------------------------------------------------ helpers

    /** Plain decimal text (never scientific notation) for Lua's tonumber and Redis GEOADD. */
    static String plain(double v) {
        return BigDecimal.valueOf(v).toPlainString();
    }

    /** A Redis number (integer or score) as epoch ms, or null when empty / unparseable (logged, value not echoed). */
    private static Long longOrNull(Object o) {
        String v = o == null ? "" : String.valueOf(o);
        if (v.isEmpty()) {
            return null;
        }
        try {
            return (long) Double.parseDouble(v);
        } catch (NumberFormatException e) {
            log.warn("event=sweep_bad_number length={}", v.length());
            return null;
        }
    }

    private static long asLong(Object o) {
        return o instanceof Number n ? n.longValue() : Long.parseLong(String.valueOf(o));
    }

    private static UUID uuidOrNull(Object o) {
        if (o == null) {
            return null;
        }
        String s = o instanceof byte[] b ? new String(b, StandardCharsets.UTF_8) : o.toString();
        try {
            return UUID.fromString(s);
        } catch (IllegalArgumentException e) {
            log.warn("event=redis_member_not_a_uuid value_length={}", s.length());
            return null;
        }
    }
}
