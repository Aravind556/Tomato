package com.tomato.live.common.redis;

import com.tomato.live.common.config.AppProperties;
import io.lettuce.core.RedisBusyException;
import io.lettuce.core.RedisCommandTimeoutException;
import io.lettuce.core.RedisConnectionException;
import io.lettuce.core.RedisLoadingException;
import io.lettuce.core.RedisReadOnlyException;
import java.io.IOException;
import java.time.Duration;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.LongAdder;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.LongSupplier;
import java.util.function.Supplier;
import java.util.random.RandomGenerator;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.QueryTimeoutException;
import org.springframework.data.redis.RedisConnectionFailureException;

/**
 * A small hand-rolled circuit breaker in front of Redis (CONTEXT.md D18). Hand-rolled instead of
 * Resilience4j: the behaviour needed is ~100 lines (three states, one probe, a jittered Retry-After, a
 * recovery-grace clock tied to the Redis {@code run_id}), and a library would add a dependency, its own
 * config namespace and AOP wiring for less control over exactly those details.
 * <ul>
 *   <li><b>CLOSED</b>: every call goes to Redis. {@code failureThreshold} consecutive Redis failures or
 *       timeouts open the breaker.</li>
 *   <li><b>OPEN</b>: calls are shed immediately with {@link RedisUnavailableException} (503 + random
 *       {@code Retry-After}) without touching Redis, for {@code openFor}.</li>
 *   <li><b>HALF_OPEN</b>: after the cool-down exactly one call (any caller: a ping or a presence worker) is the
 *       probe; everyone else is still shed. Probe success → CLOSED; probe failure → OPEN again. A probe that
 *       throws an {@link Error} (or anything that is not a RuntimeException) is a failure and the Error is
 *       rethrown; the probe permit is always released ({@code finally}), so the breaker can never stay stuck
 *       HALF_OPEN.</li>
 * </ul>
 * Recovery grace: when the breaker closes after being open, or the Redis {@code run_id} changes (a Redis
 * restart; see {@link #observeRunId}), and at process start, {@link #inRecoveryGrace} is true for one offline
 * window, so presence workers never mark a rider offline only because its pings could not be recorded.
 * <p>
 * Only <b>unavailability</b> counts as a breaker failure (see {@link #isRedisFailure}): connection failures,
 * command timeouts, and the server replies that mean "cannot serve right now" (LOADING, BUSY, READONLY).
 * Everything else, notably a Lua runtime error or a bad-argument / WRONGTYPE reply ({@code RedisSystemException}
 * wrapping a {@code RedisCommandExecutionException}), means Redis answered: it does not count, the breaker
 * treats the call as a success (a probe closes it) and the exception is rethrown unchanged, so the request gets
 * a logged 500 {@code INTERNAL_ERROR} from {@code GlobalExceptionHandler} and a worker tick reports FAILED.
 * Uses a monotonic clock ({@code System.nanoTime}), since these are process-local durations, not data expiries.
 */
public class RedisCircuitBreaker {

    private static final Logger log = LoggerFactory.getLogger(RedisCircuitBreaker.class);

    public enum State { CLOSED, OPEN, HALF_OPEN }

    private enum Permit { NORMAL, PROBE }

    /** Read-only view for {@code GET /api/admin/metrics}. */
    public record Snapshot(State state, int consecutiveFailures, long opens, long probes, long failures,
                           long shed, Map<String, Long> shedByOperation) {
    }

    private final int failureThreshold;
    private final long openForNanos;
    private final int retryAfterMinSeconds;
    private final int retryAfterMaxSeconds;
    private final LongSupplier nanoClock;
    private final RandomGenerator random;

    private final ReentrantLock lock = new ReentrantLock();
    private volatile State state = State.CLOSED;
    private long openedAtNanos;
    private boolean probeInFlight;
    /** Thread running the current probe; lets the {@code finally} safety net release only its own permit. */
    private Thread probeOwner;
    private final AtomicInteger consecutiveFailures = new AtomicInteger();

    private volatile long recoveredAtNanos;
    private volatile String lastRunId;

    private final LongAdder opens = new LongAdder();
    private final LongAdder probes = new LongAdder();
    private final LongAdder failures = new LongAdder();
    private final LongAdder shed = new LongAdder();
    private final Map<String, LongAdder> shedByOperation = new ConcurrentHashMap<>();

    public RedisCircuitBreaker(AppProperties.RedisBreaker config, LongSupplier nanoClock, RandomGenerator random) {
        this.failureThreshold = config.failureThreshold();
        this.openForNanos = config.openFor().toNanos();
        this.retryAfterMinSeconds = (int) config.retryAfterMin().toSeconds();
        this.retryAfterMaxSeconds = (int) config.retryAfterMax().toSeconds();
        this.nanoClock = nanoClock;
        this.random = random;
        this.recoveredAtNanos = nanoClock.getAsLong(); // process start counts as a recovery (see class doc)
    }

    /**
     * Runs {@code action} (one Redis round trip) through the breaker. {@code operation} names the caller for
     * the shed counters and logs (e.g. {@code ping}, {@code sweep}).
     *
     * @throws RedisUnavailableException when shed (OPEN / probe busy) or when the action failed in Redis
     */
    public <T> T call(String operation, Supplier<T> action) {
        Permit permit = acquire();
        if (permit == null) {
            shed.increment();
            shedByOperation.computeIfAbsent(operation, k -> new LongAdder()).increment();
            throw new RedisUnavailableException(operation, true, retryAfterSeconds(), null);
        }
        boolean settled = false;
        try {
            T result;
            try {
                result = action.get();
            } catch (RuntimeException e) {
                if (isRedisFailure(e)) {
                    onFailure(permit, operation, e);
                    settled = true;
                    throw new RedisUnavailableException(operation, false, retryAfterSeconds(), e);
                }
                // Redis answered (script error, bad argument, our parsing): not an outage. Rethrown unchanged → 500.
                onSuccess(permit);
                settled = true;
                throw e;
            } catch (Throwable t) {
                // An Error (OutOfMemoryError, StackOverflowError, an assertion) or a sneaky checked exception: we
                // cannot tell that Redis is healthy, so it counts as a failure (a probe re-opens the breaker).
                onFailure(permit, operation, t);
                settled = true;
                throw t;
            }
            onSuccess(permit);
            settled = true;
            return result;
        } finally {
            if (!settled) {
                releaseProbe(permit, operation);
            }
        }
    }

    /** {@code call} for actions without a result. */
    public void run(String operation, Runnable action) {
        call(operation, () -> {
            action.run();
            return null;
        });
    }

    public State state() {
        return state;
    }

    /**
     * True for {@code window} after the last recovery: process start, the breaker closing after being open, or
     * a changed Redis {@code run_id}. Presence workers do not mark anyone offline during this time.
     */
    public boolean inRecoveryGrace(Duration window) {
        return nanoClock.getAsLong() - recoveredAtNanos < window.toNanos();
    }

    /**
     * Records the Redis {@code run_id} seen by a worker. A different value than last time means Redis restarted
     * (its liveness data may be gone), which starts a recovery grace. The first value seen is the baseline.
     */
    public void observeRunId(String runId) {
        if (runId == null || runId.isBlank()) {
            return;
        }
        String previous = lastRunId;
        lastRunId = runId;
        if (previous != null && !previous.equals(runId)) {
            recoveredAtNanos = nanoClock.getAsLong();
            log.warn("event=redis_restart_detected previous_run_id={} run_id={} recovery_grace=started", previous,
                    runId);
        }
    }

    public Snapshot snapshot() {
        Map<String, Long> byOp = new TreeMap<>();
        shedByOperation.forEach((op, n) -> byOp.put(op, n.sum()));
        return new Snapshot(state, consecutiveFailures.get(), opens.sum(), probes.sum(), failures.sum(), shed.sum(),
                byOp);
    }

    /** A random whole number of seconds in [retry-after-min, retry-after-max], so shed clients do not retry in sync. */
    int retryAfterSeconds() {
        return retryAfterMinSeconds == retryAfterMaxSeconds
                ? retryAfterMinSeconds
                : random.nextInt(retryAfterMinSeconds, retryAfterMaxSeconds + 1);
    }

    // ------------------------------------------------------------------ state machine

    /** NORMAL or PROBE permit, or null when the call must be shed. */
    private Permit acquire() {
        if (state == State.CLOSED) {
            return Permit.NORMAL;
        }
        lock.lock();
        try {
            switch (state) {
                case CLOSED:
                    return Permit.NORMAL;
                case OPEN:
                    if (nanoClock.getAsLong() - openedAtNanos < openForNanos) {
                        return null;
                    }
                    state = State.HALF_OPEN;
                    probeInFlight = true;
                    probeOwner = Thread.currentThread();
                    probes.increment();
                    log.info("event=redis_breaker_half_open probe=started");
                    return Permit.PROBE;
                case HALF_OPEN:
                default:
                    if (probeInFlight) {
                        return null;
                    }
                    probeInFlight = true;
                    probeOwner = Thread.currentThread();
                    probes.increment();
                    return Permit.PROBE;
            }
        } finally {
            lock.unlock();
        }
    }

    private void onSuccess(Permit permit) {
        if (permit == Permit.PROBE) {
            lock.lock();
            try {
                state = State.CLOSED;
                probeInFlight = false;
                probeOwner = null;
                consecutiveFailures.set(0);
                recoveredAtNanos = nanoClock.getAsLong();
            } finally {
                lock.unlock();
            }
            log.warn("event=redis_breaker_closed recovery_grace=started");
            return;
        }
        if (consecutiveFailures.get() != 0) {
            consecutiveFailures.set(0);
        }
    }

    private void onFailure(Permit permit, String operation, Throwable e) {
        failures.increment();
        if (permit == Permit.PROBE) {
            lock.lock();
            try {
                state = State.OPEN;
                openedAtNanos = nanoClock.getAsLong();
                probeInFlight = false;
                probeOwner = null;
                opens.increment();
            } finally {
                lock.unlock();
            }
            log.warn("event=redis_breaker_open reason=probe_failed op={} cause={}", operation, e.getClass().getSimpleName());
            return;
        }
        int n = consecutiveFailures.incrementAndGet();
        if (n < failureThreshold) {
            log.debug("event=redis_call_failed op={} consecutive_failures={} cause={}", operation, n,
                    e.getClass().getSimpleName());
            return;
        }
        boolean opened = false;
        lock.lock();
        try {
            if (state == State.CLOSED) {
                state = State.OPEN;
                openedAtNanos = nanoClock.getAsLong();
                opens.increment();
                opened = true;
            }
        } finally {
            lock.unlock();
        }
        if (opened) {
            log.warn("event=redis_breaker_open reason=consecutive_failures failures={} op={} cause={} open_for_ms={}",
                    n, operation, e.getClass().getSimpleName(), openForNanos / 1_000_000);
        }
    }

    /**
     * Safety net run in {@code finally} when settling did not complete (onSuccess / onFailure itself threw): a
     * probe permit must never outlive its call. The probe is treated as failed: OPEN again for a fresh cool-down,
     * so a new probe is allowed after it instead of every call being shed forever by a permit nobody holds. Only
     * the thread that holds the permit releases it, so a newer probe of another thread is never touched.
     */
    private void releaseProbe(Permit permit, String operation) {
        if (permit != Permit.PROBE) {
            return;
        }
        boolean leaked;
        lock.lock();
        try {
            leaked = probeInFlight && probeOwner == Thread.currentThread();
            if (leaked) {
                state = State.OPEN;
                openedAtNanos = nanoClock.getAsLong();
                probeInFlight = false;
                probeOwner = null;
                opens.increment();
            }
        } finally {
            lock.unlock();
        }
        if (leaked) {
            log.warn("event=redis_breaker_open reason=probe_not_settled op={}", operation);
        }
    }

    /**
     * True when {@code e} (or a cause) means Redis could not serve the call: Spring's
     * {@link RedisConnectionFailureException} / {@link QueryTimeoutException} (what Lettuce connection errors and
     * command timeouts are translated to), the raw Lettuce {@link RedisConnectionException} /
     * {@link RedisCommandTimeoutException}, a {@link TimeoutException} or an {@link IOException} (socket closed,
     * refused, reset), and the "not now" replies {@link RedisLoadingException} (restarting, loading the dataset),
     * {@link RedisBusyException} (a script is hogging the server) and {@link RedisReadOnlyException} (writing to a
     * replica after a failover). Script errors, WRONGTYPE, bad arguments, NOSCRIPT, interrupts and our own
     * parsing errors are not.
     */
    static boolean isRedisFailure(Throwable e) {
        Throwable t = e;
        for (int depth = 0; t != null && depth < 16; depth++, t = t.getCause()) {
            if (t instanceof RedisConnectionFailureException
                    || t instanceof QueryTimeoutException
                    || t instanceof RedisConnectionException
                    || t instanceof RedisCommandTimeoutException
                    || t instanceof TimeoutException
                    || t instanceof IOException
                    || t instanceof RedisLoadingException
                    || t instanceof RedisBusyException
                    || t instanceof RedisReadOnlyException) {
                return true;
            }
        }
        return false;
    }
}
