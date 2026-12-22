package com.tomato.live.common.config;

import java.util.List;
import java.util.UUID;

/**
 * The single place where Redis key names are defined (CONTEXT.md §7). Never build a key from a
 * string literal anywhere else. Every key starts with one of {@link #OWNED_PREFIXES}; DbResetRunner
 * refuses to flush a Redis database that holds any other key.
 */
public final class RedisKeys {

    /** GEO set of rider positions (member = rider id). */
    public static final String RIDERS_GEO = "riders:geo";
    /** ZSET rider id → last ping epoch millis (liveness). */
    public static final String RIDERS_LAST_SEEN = "riders:last_seen";
    /** STREAM of dispatch jobs. */
    public static final String DISPATCH_JOBS = "dispatch:jobs";
    /** Consumer group on {@link #DISPATCH_JOBS} (a group name, not a key). */
    public static final String DISPATCH_GROUP = "dispatchers";
    /** ZSET order id → due epoch millis for delayed dispatch retries. */
    public static final String DISPATCH_DELAYED = "dispatch:delayed";
    /** HASH surge cell → multiplier. */
    public static final String SURGE_CELLS = "surge:cells";
    /** Approximate MAXLEN for {@link #orderTrail(UUID)}. */
    public static final long ORDER_TRAIL_MAXLEN = 500;
    /** Pub/Sub pattern matching every {@link #orderChannel(UUID)}. */
    public static final String ORDER_CHANNEL_PATTERN = "order:*";

    private static final String RIDER_PREFIX = "rider:";
    private static final String ORDER_PREFIX = "order:";
    private static final String RATE_LIMIT_PREFIX = "rl:";

    /** Every key this app writes starts with one of these. */
    public static final List<String> OWNED_PREFIXES =
            List.of("riders:", RIDER_PREFIX, "dispatch:", ORDER_PREFIX, "surge:", RATE_LIMIT_PREFIX);

    private RedisKeys() {
    }

    /** True when {@code key} has one of our prefixes. */
    public static boolean isOwned(String key) {
        return OWNED_PREFIXES.stream().anyMatch(key::startsWith);
    }

    /** HASH lat, lng, speed, heading, ts for one rider. */
    public static String rider(UUID riderId) {
        return RIDER_PREFIX + riderId;
    }

    /** SET of active order ids held by one rider. */
    public static String riderOrders(UUID riderId) {
        return RIDER_PREFIX + riderId + ":orders";
    }

    /** Pub/Sub channel for live tracking of one order. */
    public static String orderChannel(UUID orderId) {
        return ORDER_PREFIX + orderId;
    }

    /** STREAM of rider positions for one order (MAXLEN ~{@value #ORDER_TRAIL_MAXLEN}). */
    public static String orderTrail(UUID orderId) {
        return ORDER_PREFIX + orderId + ":trail";
    }

    /** Rate-limit bucket for one subject (token subject) and time bucket. */
    public static String rateLimit(String subject, long bucket) {
        return RATE_LIMIT_PREFIX + subject + ":" + bucket;
    }
}
