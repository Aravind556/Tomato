package com.tomato.live.dispatch.repository;

import com.tomato.live.common.config.AppProperties;
import com.tomato.live.common.config.RedisKeys;
import com.tomato.live.common.redis.RedisCircuitBreaker;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.core.io.ClassPathResource;
import org.springframework.data.redis.connection.RedisConnection;
import org.springframework.data.redis.connection.stream.ByteRecord;
import org.springframework.data.redis.connection.stream.Consumer;
import org.springframework.data.redis.connection.stream.ReadOffset;
import org.springframework.data.redis.connection.stream.StreamOffset;
import org.springframework.data.redis.connection.stream.StreamReadOptions;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.data.redis.core.script.RedisScript;
import org.springframework.stereotype.Component;

/**
 * The dispatch queue (step 5, PRD §3.5): Redis Stream {@code dispatch:jobs} with consumer group {@code dispatchers},
 * plus the {@code dispatch:delayed} ZSET of retries (score = due epoch ms on the Redis clock). A concrete class on
 * purpose: everything that knows about Streams is here, so the transport can be swapped later.
 * <p>
 * A job is {@code {order_id, reason}}; {@code reason} ({@link Trigger}) is informational only (logs), the handler
 * re-reads the order. Jobs are at-least-once: duplicates for the same order are harmless, because handling re-checks
 * the order under its row lock. Every call except the consumer's blocking read goes through the
 * {@link RedisCircuitBreaker}; the blocking read must not (an empty BLOCK is a success, and a consumer's read timeout
 * must never open the breaker that sheds pings, CONTEXT.md §5), so it runs on the caller's own connection, taken
 * from the consumers' own connection factory ({@code common/redis/StreamReadConnections}, command timeout
 * {@code app.dispatch.consumer-command-timeout}, 2 s, well above the BLOCK) so a late reply never strands an entry.
 * <p>
 * Every XADD (here, in the delayed-retry move and in the reconciler) also sets the order's "recently enqueued"
 * marker {@code dispatch:enqueued:{id}} (TTL {@code reconcile-min-age}) in the same script: the reconciler skips an
 * order while it lives, so it adds at most one job per order per reconcile-min-age, even while an older entry is
 * still pending in a consumer's PEL.
 * <p>
 * This class knows nothing about transactions: callers enqueue only after their change committed
 * ({@code dispatch/service/DispatchEnqueuer}); a lost XADD (crash, Redis outage) is repaired by the reconciler,
 * never by a DB write here (D13).
 */
@Component // not @Repository: no JPA exception-translation proxy around Redis calls
public class DispatchQueue {

    private static final Logger log = LoggerFactory.getLogger(DispatchQueue.class);

    /** Job field names (stream entry fields; CONTEXT.md §7). */
    public static final String FIELD_ORDER_ID = "order_id";
    public static final String FIELD_REASON = "reason";

    /** Why a job was enqueued (CONTEXT.md §7; logs only). */
    public enum Trigger {
        /** The order became READY. */
        READY,
        /** A delayed retry became due ({@code dispatch:delayed}). */
        RETRY,
        /** The order's offer expired. */
        OFFER_EXPIRED,
        /** The order's offer was declined. */
        OFFER_DECLINED,
        /** The reconciler (outbox) found the order waiting without a job. */
        RECONCILE
    }

    /**
     * One job read from the stream; {@code orderId} is null when the entry is malformed or was trimmed.
     * {@code deliveries}: how often the entry has been delivered, this delivery included (1 for a fresh read;
     * XAUTOCLAIM increments it).
     */
    public record Job(String entryId, UUID orderId, String reason, long deliveries) {
    }

    /** One reconciler run over candidate orders: re-enqueued, skipped (retry waiting), skipped (recent job). */
    public record ReconcileResult(long enqueued, long scheduled, long recent) {
    }

    /** Result of {@link #claimIdle}: the claimed jobs and the cursor for the next call ("0-0" = scan done). */
    public record Claimed(String nextCursor, List<Job> jobs) {
    }

    /** One poll of {@code dispatch:delayed}: retries moved, and the sampled queue sizes. */
    public record PollResult(long moved, long streamLength, long pendingEntries, long delayed) {
    }

    private static final RedisScript<Long> GROUP = new DefaultRedisScript<>(read("lua/dispatch_group.lua"), Long.class);
    private static final RedisScript<Long> ENQUEUE =
            new DefaultRedisScript<>(read("lua/dispatch_enqueue.lua"), Long.class);
    @SuppressWarnings("rawtypes")
    private static final RedisScript<List> RECONCILE =
            new DefaultRedisScript<>(read("lua/dispatch_reconcile.lua"), List.class);
    private static final RedisScript<Long> DEL_CONSUMER =
            new DefaultRedisScript<>(read("lua/dispatch_delconsumer.lua"), Long.class);
    private static final RedisScript<Long> SCHEDULE =
            new DefaultRedisScript<>(read("lua/dispatch_schedule.lua"), Long.class);
    @SuppressWarnings("rawtypes")
    private static final RedisScript<List> MOVE_DUE =
            new DefaultRedisScript<>(read("lua/dispatch_move_due.lua"), List.class);
    private static final RedisScript<Long> ACK = new DefaultRedisScript<>(read("lua/dispatch_ack.lua"), Long.class);
    @SuppressWarnings("rawtypes")
    private static final RedisScript<List> CLAIM = new DefaultRedisScript<>(read("lua/dispatch_claim.lua"), List.class);

    private static final byte[] JOBS_KEY = RedisKeys.DISPATCH_JOBS.getBytes(StandardCharsets.UTF_8);

    private final StringRedisTemplate redis;
    private final RedisCircuitBreaker breaker;
    private final long streamMaxLen;
    /** TTL of the "recently enqueued" marker = reconcile-min-age (ms, as a script argument). */
    private final String markerTtlMs;

    public DispatchQueue(StringRedisTemplate redis, RedisCircuitBreaker breaker, AppProperties properties) {
        this.redis = redis;
        this.breaker = breaker;
        this.streamMaxLen = properties.dispatch().streamMaxLen();
        this.markerTtlMs = Long.toString(properties.dispatch().reconcileMinAge().toMillis());
    }

    // ------------------------------------------------------------------ producers

    /** XADD one job now (see {@link #enqueueAll}). Throws when Redis is unavailable. */
    public void enqueue(UUID orderId, Trigger trigger) {
        enqueueAll(List.of(orderId), trigger);
    }

    /**
     * XADD one job per order (MAXLEN ~ {@code stream-max-len}) and set each order's "recently enqueued" marker, in
     * ONE script call (an expiry batch is one round trip). Returns the number of jobs added. Throws when Redis is
     * unavailable (nothing or everything was added: a script runs atomically).
     */
    public long enqueueAll(Collection<UUID> orderIds, Trigger trigger) {
        if (orderIds.isEmpty()) {
            return 0;
        }
        List<String> keys = new ArrayList<>(orderIds.size() + 1);
        List<String> args = new ArrayList<>(orderIds.size() + 5);
        keys.add(RedisKeys.DISPATCH_JOBS);
        args.addAll(List.of(Long.toString(streamMaxLen), FIELD_ORDER_ID, FIELD_REASON, trigger.name(), markerTtlMs));
        for (UUID id : orderIds) {
            keys.add(RedisKeys.dispatchEnqueued(id));
            args.add(id.toString());
        }
        Long added = breaker.call("dispatch_enqueue", () -> redis.execute(ENQUEUE, keys, args.toArray()));
        return added == null ? 0 : added;
    }

    /** Schedules a retry {@code delay} from now (Redis clock; an earlier pending retry is kept). Throws on failure. */
    public long scheduleRetry(UUID orderId, Duration delay) {
        Long due = breaker.call("dispatch_schedule", () -> redis.execute(SCHEDULE,
                List.of(RedisKeys.DISPATCH_DELAYED), orderId.toString(), Long.toString(Math.max(0, delay.toMillis()))));
        return due == null ? 0 : due;
    }

    /**
     * The reconciler's enqueue: for each candidate order, atomically, skip it when a retry is waiting in
     * {@code dispatch:delayed} or a job was enqueued within reconcile-min-age (marker), else XADD a
     * {@link Trigger#RECONCILE} job and set the marker. One round trip.
     */
    public ReconcileResult reconcile(List<UUID> orderIds) {
        if (orderIds.isEmpty()) {
            return new ReconcileResult(0, 0, 0);
        }
        List<String> keys = new ArrayList<>(orderIds.size() + 2);
        List<String> args = new ArrayList<>(orderIds.size() + 5);
        keys.add(RedisKeys.DISPATCH_JOBS);
        keys.add(RedisKeys.DISPATCH_DELAYED);
        args.addAll(List.of(Long.toString(streamMaxLen), FIELD_ORDER_ID, FIELD_REASON, Trigger.RECONCILE.name(),
                markerTtlMs));
        for (UUID id : orderIds) {
            keys.add(RedisKeys.dispatchEnqueued(id));
            args.add(id.toString());
        }
        List<?> out = breaker.call("dispatch_reconcile", () -> redis.execute(RECONCILE, keys, args.toArray()));
        return new ReconcileResult(asLong(out.get(0)), asLong(out.get(1)), asLong(out.get(2)));
    }

    /** Moves up to {@code limit} due retries to the stream (one atomic script) and samples the queue sizes. */
    public PollResult moveDue(int limit) {
        List<?> out = breaker.call("dispatch_move_due", () -> redis.execute(MOVE_DUE,
                List.of(RedisKeys.DISPATCH_DELAYED, RedisKeys.DISPATCH_JOBS), Integer.toString(limit),
                Long.toString(streamMaxLen), RedisKeys.DISPATCH_GROUP, FIELD_ORDER_ID, FIELD_REASON,
                Trigger.RETRY.name(), RedisKeys.DISPATCH_ENQUEUED_PREFIX, markerTtlMs));
        return new PollResult(asLong(out.get(0)), asLong(out.get(1)), asLong(out.get(2)), asLong(out.get(3)));
    }

    // ------------------------------------------------------------------ consumers

    /** Creates the consumer group if missing (MKSTREAM, from id 0). Returns true when it was created now. */
    public boolean ensureGroup() {
        Long created = breaker.call("dispatch_group", () -> redis.execute(GROUP, List.of(RedisKeys.DISPATCH_JOBS),
                RedisKeys.DISPATCH_GROUP));
        return created != null && created == 1L;
    }

    /**
     * XREADGROUP ... BLOCK on the caller's own connection (from {@code StreamReadConnections}: its command timeout
     * clearly exceeds {@code block}), NOT through the circuit breaker (see class doc). Returns
     * an empty list when nothing arrived within {@code block}. Throws on a Redis error (e.g. NOGROUP after a flush:
     * see {@link #isMissingGroup}).
     */
    public List<Job> read(RedisConnection connection, String consumer, int count, Duration block) {
        List<ByteRecord> records = connection.streamCommands().xReadGroup(
                Consumer.from(RedisKeys.DISPATCH_GROUP, consumer),
                StreamReadOptions.empty().count(count).block(block),
                StreamOffset.create(JOBS_KEY, ReadOffset.lastConsumed()));
        List<Job> jobs = new ArrayList<>();
        if (records == null) {
            return jobs;
        }
        for (ByteRecord r : records) {
            String orderId = null;
            String reason = null;
            for (Map.Entry<byte[], byte[]> e : r.getValue().entrySet()) {
                String field = new String(e.getKey(), StandardCharsets.UTF_8);
                if (FIELD_ORDER_ID.equals(field)) {
                    orderId = new String(e.getValue(), StandardCharsets.UTF_8);
                } else if (FIELD_REASON.equals(field)) {
                    reason = new String(e.getValue(), StandardCharsets.UTF_8);
                }
            }
            jobs.add(new Job(r.getId().getValue(), uuidOrNull(orderId), reason, 1));
        }
        return jobs;
    }

    /** XACK + XDEL of handled entries (one script). */
    public long ack(Collection<String> entryIds) {
        if (entryIds.isEmpty()) {
            return 0;
        }
        List<String> args = new ArrayList<>(entryIds.size() + 1);
        args.add(RedisKeys.DISPATCH_GROUP);
        args.addAll(entryIds);
        Long acked = breaker.call("dispatch_ack", () -> redis.execute(ACK, List.of(RedisKeys.DISPATCH_JOBS),
                args.toArray()));
        return acked == null ? 0 : acked;
    }

    /** XAUTOCLAIM to {@code consumer}: entries pending at least {@code minIdle}, from {@code cursor}. */
    public Claimed claimIdle(String consumer, Duration minIdle, String cursor, int count) {
        List<?> out = breaker.call("dispatch_claim", () -> redis.execute(CLAIM, List.of(RedisKeys.DISPATCH_JOBS),
                RedisKeys.DISPATCH_GROUP, consumer, Long.toString(minIdle.toMillis()), cursor, Integer.toString(count),
                FIELD_ORDER_ID, FIELD_REASON));
        List<Job> jobs = new ArrayList<>();
        // {cursor, id, order_id, reason, deliveries, id, order_id, reason, deliveries, ...}
        for (int i = 1; i + 3 < out.size(); i += 4) {
            String orderId = String.valueOf(out.get(i + 1));
            jobs.add(new Job(String.valueOf(out.get(i)), orderId.isEmpty() ? null : uuidOrNull(orderId),
                    String.valueOf(out.get(i + 2)), asLong(out.get(i + 3))));
        }
        return new Claimed(String.valueOf(out.get(0)), jobs);
    }

    /**
     * Clean stop: removes {@code consumer} from the group if it has no pending entries (atomic check-and-delete:
     * XGROUP DELCONSUMER would drop pending entries). Returns 1 deleted, 0 kept (entries pending), -1 no group.
     */
    public long removeConsumerIfIdle(String consumer) {
        Long r = breaker.call("dispatch_del_consumer", () -> redis.execute(DEL_CONSUMER,
                List.of(RedisKeys.DISPATCH_JOBS), RedisKeys.DISPATCH_GROUP, consumer));
        return r == null ? -1 : r;
    }

    /** True when {@code e} (or a cause) is Redis' NOGROUP reply: the stream or group is gone (e.g. FLUSHDB). */
    public static boolean isMissingGroup(Throwable e) {
        for (Throwable t = e; t != null; t = t.getCause()) {
            if (t.getMessage() != null && t.getMessage().contains("NOGROUP")) {
                return true;
            }
            if (t.getCause() == t) {
                break;
            }
        }
        return false;
    }

    // ------------------------------------------------------------------ helpers

    private static long asLong(Object o) {
        return o instanceof Number n ? n.longValue() : Long.parseLong(String.valueOf(o));
    }

    private static UUID uuidOrNull(String s) {
        if (s == null || s.isEmpty()) {
            return null;
        }
        try {
            return UUID.fromString(s);
        } catch (IllegalArgumentException e) {
            log.warn("event=dispatch_job_bad_order_id value_length={}", s.length());
            return null;
        }
    }

    private static String read(String path) {
        try (var in = new ClassPathResource(path).getInputStream()) {
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new IllegalStateException("cannot read " + path, e);
        }
    }
}
