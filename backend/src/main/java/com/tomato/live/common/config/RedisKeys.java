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
    /**
     * ZSET rider id → epoch millis on the Redis clock ({@code TIME}), used only for liveness (membership, sweep
     * cutoff): the last ping for a rider that has pinged; for a never-pinged eval rider the seed time shifted by
     * (never-pinged window − offline window) (CONTEXT.md D19). Never read a score as a last-seen time: use
     * {@code ts} / {@code seeded_at} in {@link #rider(UUID)}.
     */
    public static final String RIDERS_LAST_SEEN = "riders:last_seen";
    /**
     * SET of rider ids whose ping found them absent from {@link #RIDERS_LAST_SEEN} (new or back from offline).
     * The came-online flusher SPOPs it and marks them online in Postgres in batches (CONTEXT.md D17).
     */
    public static final String RIDERS_CAME_ONLINE = "riders:came_online";
    /** STREAM of dispatch jobs. */
    public static final String DISPATCH_JOBS = "dispatch:jobs";
    /** Consumer group on {@link #DISPATCH_JOBS} (a group name, not a key). */
    public static final String DISPATCH_GROUP = "dispatchers";
    /** ZSET order id → due epoch millis for delayed dispatch retries. */
    public static final String DISPATCH_DELAYED = "dispatch:delayed";
    /**
     * Prefix of {@link #dispatchEnqueued(UUID)}. Public because {@code lua/dispatch_move_due.lua} learns the order
     * ids only inside the script and builds the marker key from this prefix (passed as an ARGV).
     */
    public static final String DISPATCH_ENQUEUED_PREFIX = "dispatch:enqueued:";
    /** Limit names used in {@link #rateLimit(String, String)}. */
    public static final String RATE_LIMIT_ORDERS = "orders";
    public static final String RATE_LIMIT_PINGS = "pings";
    public static final String RATE_LIMIT_SUPPORT = "support";
    /** Approximate MAXLEN for {@link #orderTrail(UUID)}. */
    public static final long ORDER_TRAIL_MAXLEN = 500;
    /** Suffix of {@link #orderTrail(UUID)}; ping.lua builds the key from {@link #orderChannelPrefix()}, id and this. */
    public static final String ORDER_TRAIL_SUFFIX = ":trail";
    /** Pub/Sub pattern matching every {@link #orderChannel(UUID)}. */
    public static final String ORDER_CHANNEL_PATTERN = "order:*";

    private static final String RIDER_PREFIX = "rider:";
    private static final String ORDER_PREFIX = "order:";
    private static final String RATE_LIMIT_PREFIX = "rl:";

    /** Every key this app writes starts with one of these. */
    public static final List<String> OWNED_PREFIXES =
            List.of("riders:", RIDER_PREFIX, "dispatch:", ORDER_PREFIX, RATE_LIMIT_PREFIX);

    private RedisKeys() {
    }

    /** True when {@code key} has one of our prefixes. */
    public static boolean isOwned(String key) {
        return OWNED_PREFIXES.stream().anyMatch(key::startsWith);
    }

    /**
     * HASH of one rider's newest accepted ping: lat, lng, heading, speed (m/s, as sent), ts (epoch ms, orders
     * pings only; present = the rider has really pinged, D19), speed_ewma (m/s, clamped samples; ETA input),
     * seeded_at (epoch ms, eval seed only). Written by {@code lua/ping.lua} and {@code lua/seed_riders.lua}.
     */
    public static String rider(UUID riderId) {
        return RIDER_PREFIX + riderId;
    }

    /** SET of active order ids held by one rider. */
    public static String riderOrders(UUID riderId) {
        return RIDER_PREFIX + riderId + ":orders";
    }

    /**
     * STRING marker "a dispatch job for this order was XADDed recently" (step 5 review). Set with a TTL of
     * {@code app.dispatch.reconcile-min-age} in the same script as every XADD to {@link #DISPATCH_JOBS}; the
     * reconciler does not re-enqueue an order while its marker exists, so it adds at most one job per order per
     * reconcile-min-age even when an earlier entry is still pending (unacked) in a consumer's PEL.
     */
    public static String dispatchEnqueued(UUID orderId) {
        return DISPATCH_ENQUEUED_PREFIX + orderId;
    }

    /** Prefix of every {@link #orderChannel(UUID)}; ping.lua appends the order id itself (one round trip). */
    public static String orderChannelPrefix() {
        return ORDER_PREFIX;
    }

    /** Pub/Sub channel for live tracking of one order. */
    public static String orderChannel(UUID orderId) {
        return ORDER_PREFIX + orderId;
    }

    /**
     * STREAM of rider positions for one order: lat, lng, ts (epoch ms), one entry per stored ping while the rider
     * holds the order (MAXLEN ~{@value #ORDER_TRAIL_MAXLEN}, TTL {@code app.tracking.trail-ttl}). Written by ping.lua.
     */
    public static String orderTrail(UUID orderId) {
        return ORDER_PREFIX + orderId + ORDER_TRAIL_SUFFIX;
    }

    /** HASH token bucket of one limit ("orders", "pings", "support") for one token subject: tokens, at (token_bucket.lua). */
    public static String rateLimit(String limit, String subject) {
        return RATE_LIMIT_PREFIX + limit + ":" + subject;
    }
}
