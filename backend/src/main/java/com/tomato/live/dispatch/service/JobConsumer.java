package com.tomato.live.dispatch.service;

import com.tomato.live.common.config.AppProperties;
import com.tomato.live.common.redis.RedisCircuitBreaker;
import com.tomato.live.common.redis.RedisUnavailableException;
import com.tomato.live.dispatch.repository.DispatchQueue;
import com.tomato.live.dispatch.repository.DispatchQueue.Job;
import java.sql.SQLNonTransientConnectionException;
import java.sql.SQLTransientException;
import java.time.Duration;
import java.util.List;
import java.util.function.LongSupplier;
import java.util.function.Supplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.dao.TransientDataAccessException;
import org.springframework.data.redis.connection.RedisConnection;
import org.springframework.transaction.CannotCreateTransactionException;

/**
 * One stream consumer of the {@code dispatchers} group: {@link #pollOnce} reads one job (XREADGROUP ... BLOCK on its
 * own connection, from the consumers' own connection factory), handles it with {@link DispatchService#dispatch} and
 * acknowledges it ONLY when handling completed (every {@link DispatchService.Outcome} counts as handled). A failed
 * handling (DB down, pool exhausted, Redis error) leaves the entry pending: XAUTOCLAIM hands it to a consumer again
 * after {@code claim-min-idle}, and the reconciler re-enqueues the order anyway (D14: dispatch is delayed, never
 * dropped). One consumer per process (the "claimer") also runs XAUTOCLAIM every {@code claim-interval}.
 * <p>
 * Gate: nothing is read while the Redis breaker is not CLOSED (OPEN or HALF_OPEN): a job read then would only be
 * shed by the breaker inside {@code dispatch} and stranded in this consumer's PEL until a claim. The consumer never
 * calls through the breaker before reading, so it never takes the HALF_OPEN probe; the presence workers (came-online
 * flush every second, sweep, reconcile) and pings do, so recovery never waits for dispatch.
 * <p>
 * Claimed batches: each job is handled on its own; a job that fails is left pending and the rest of the batch is
 * still handled, unless the failure is an outage (DB / Redis unavailable: {@link #isOutage}), which stops the batch
 * (the next one would fail the same way after another connection timeout). A claimed job delivered more than
 * {@code max-deliveries} times is a poison job: it is acknowledged and deleted without handling
 * ({@code event=dispatch_job_dead_lettered}, metric {@code jobs_dead_lettered}); the reconciler re-enqueues the order
 * later if it is still waiting.
 * <p>
 * Not thread-safe: each instance is driven by exactly one thread ({@link DispatchWorkers}).
 */
final class JobConsumer {

    private static final Logger log = LoggerFactory.getLogger(JobConsumer.class);

    /** What one poll did (tests and backoff). */
    enum PollOutcome {
        /** The breaker is not CLOSED: nothing was read; the caller waits {@code breaker-open-wait}. */
        SKIPPED_REDIS_UNAVAILABLE,
        /** The read returned nothing within the block time. */
        IDLE,
        /** At least one job was read or claimed; all were handled (or dead-lettered) and acknowledged. */
        HANDLED,
        /** A read / ack / handling failed; unacknowledged jobs stay pending. The caller backs off. */
        FAILED
    }

    /** What one claim run did; {@code failure}: the last failed job (null when none failed). */
    private record ClaimRun(int handled, RuntimeException failure) {
    }

    private final String name;
    private final boolean claimer;
    private final DispatchService dispatch;
    private final DispatchQueue queue;
    private final RedisCircuitBreaker breaker;
    private final DispatchMetrics metrics;
    private final Supplier<RedisConnection> connections;
    private final LongSupplier nanoClock;
    private final AppProperties.Dispatch config;
    private final long claimIntervalNanos;

    private RedisConnection connection;
    private boolean groupReady;
    private String claimCursor = "0-0";
    private long nextClaimNanos;
    private int consecutiveFailures;

    JobConsumer(String name, boolean claimer, DispatchService dispatch, DispatchQueue queue,
                RedisCircuitBreaker breaker, DispatchMetrics metrics, Supplier<RedisConnection> connections,
                LongSupplier nanoClock, AppProperties.Dispatch config) {
        this.name = name;
        this.claimer = claimer;
        this.dispatch = dispatch;
        this.queue = queue;
        this.breaker = breaker;
        this.metrics = metrics;
        this.connections = connections;
        this.nanoClock = nanoClock;
        this.config = config;
        this.claimIntervalNanos = config.claimInterval().toNanos();
        this.nextClaimNanos = nanoClock.getAsLong(); // first poll claims (picks up a crashed process' entries)
    }

    String name() {
        return name;
    }

    int consecutiveFailures() {
        return consecutiveFailures;
    }

    PollOutcome pollOnce() {
        if (breaker.state() != RedisCircuitBreaker.State.CLOSED) {
            return PollOutcome.SKIPPED_REDIS_UNAVAILABLE;
        }
        try {
            if (!groupReady) {
                queue.ensureGroup();
                groupReady = true;
            }
            boolean any = false;
            if (claimer) {
                ClaimRun run = claimIfDue();
                any = run.handled() > 0;
                if (run.failure() != null) {
                    failed(run.failure());
                    return PollOutcome.FAILED;
                }
            }
            if (connection == null) {
                connection = connections.get();
            }
            List<Job> jobs = queue.read(connection, name, 1, config.readBlock());
            for (Job job : jobs) {
                handle(job);
            }
            succeeded();
            return any || !jobs.isEmpty() ? PollOutcome.HANDLED : PollOutcome.IDLE;
        } catch (RuntimeException e) {
            failed(e);
            return PollOutcome.FAILED;
        }
    }

    /** Releases the dedicated connection (shutdown, or after a failure: it may be in an unknown state). */
    void close() {
        RedisConnection c = connection;
        connection = null;
        if (c != null) {
            try {
                c.close();
            } catch (RuntimeException e) {
                log.debug("event=dispatch_consumer_close_failed consumer={} type={}", name, e.getClass().getSimpleName());
            }
        }
    }

    /**
     * Clean stop: closes the connection and removes this consumer from the group when it has no pending entries
     * (one atomic script). A consumer that still owns entries stays in the group; a live consumer (or this stable
     * name after a restart) claims them. Never throws.
     */
    void retire() {
        close();
        try {
            long r = queue.removeConsumerIfIdle(name);
            log.info("event=dispatch_consumer_retired consumer={} removed_from_group={}", name,
                    r == 1 ? "true" : r == 0 ? "false_entries_pending" : "no_group");
        } catch (RuntimeException e) {
            log.info("event=dispatch_consumer_retired consumer={} removed_from_group=false type={}", name,
                    e.getClass().getSimpleName());
        }
    }

    /** Backoff after the n-th consecutive failed poll: {@code initial} doubling up to {@code max}. */
    static Duration backoff(int consecutiveFailures, Duration initial, Duration max) {
        int n = Math.max(1, Math.min(consecutiveFailures, 30));
        long ms = initial.toMillis();
        for (int i = 1; i < n && ms < max.toMillis(); i++) {
            ms *= 2;
        }
        return Duration.ofMillis(Math.min(ms, max.toMillis()));
    }

    Duration backoff() {
        return backoff(consecutiveFailures, config.consumerBackoffInitial(), config.consumerBackoffMax());
    }

    /**
     * True when {@code e} means the DB or Redis is unavailable (not a problem of this one job): pool exhaustion /
     * connection failures ({@link CannotCreateTransactionException}, {@link DataAccessResourceFailureException},
     * {@link TransientDataAccessException} incl. query timeouts and lock failures, JDBC transient / connection
     * exceptions) and {@link RedisUnavailableException}. Such a failure stops a claimed batch.
     */
    static boolean isOutage(Throwable e) {
        Throwable t = e;
        for (int depth = 0; t != null && depth < 16; depth++, t = t.getCause()) {
            if (t instanceof RedisUnavailableException
                    || t instanceof CannotCreateTransactionException
                    || t instanceof DataAccessResourceFailureException
                    || t instanceof TransientDataAccessException
                    || t instanceof SQLTransientException
                    || t instanceof SQLNonTransientConnectionException) {
                return true;
            }
        }
        return false;
    }

    // ------------------------------------------------------------------ internals

    private ClaimRun claimIfDue() {
        long now = nanoClock.getAsLong();
        if (now - nextClaimNanos < 0) {
            return new ClaimRun(0, null);
        }
        nextClaimNanos = now + claimIntervalNanos;
        DispatchQueue.Claimed claimed = queue.claimIdle(name, config.claimMinIdle(), claimCursor,
                config.claimBatchSize());
        claimCursor = claimed.nextCursor() == null || claimed.nextCursor().isEmpty() ? "0-0" : claimed.nextCursor();
        if (!"0-0".equals(claimCursor)) {
            nextClaimNanos = now; // more idle entries to scan: continue on the next poll
        }
        if (claimed.jobs().isEmpty()) {
            return new ClaimRun(0, null);
        }
        metrics.jobsClaimed(claimed.jobs().size());
        log.info("event=dispatch_jobs_claimed consumer={} count={}", name, claimed.jobs().size());
        int handled = 0;
        RuntimeException lastFailure = null;
        for (Job job : claimed.jobs()) {
            try {
                if (job.deliveries() > config.maxDeliveries()) {
                    deadLetter(job);
                } else {
                    handle(job);
                }
                handled++;
            } catch (RuntimeException e) {
                lastFailure = e; // handle() logged it; the entry stays pending
                if (isOutage(e)) {
                    break; // the rest would fail the same way; they stay pending and are claimed again
                }
            }
        }
        return new ClaimRun(handled, lastFailure);
    }

    /** Handles one job; acknowledges only when handling completed. A handling failure propagates (no ack). */
    private void handle(Job job) {
        if (job.orderId() == null) {
            // malformed (or trimmed, XAUTOCLAIM returns no fields for deleted entries): nothing to do
            log.warn("event=dispatch_job_malformed consumer={} entry_id={}", name, job.entryId());
            queue.ack(List.of(job.entryId()));
            return;
        }
        DispatchService.Outcome outcome;
        try {
            outcome = dispatch.dispatch(job.orderId());
        } catch (RuntimeException e) {
            metrics.jobFailed();
            log.warn("event=dispatch_job_failed consumer={} order_id={} entry_id={} reason={} deliveries={} type={} "
                    + "ack=false", name, job.orderId(), job.entryId(), job.reason(), job.deliveries(),
                    e.getClass().getSimpleName());
            throw e;
        }
        metrics.jobHandled(outcome);
        queue.ack(List.of(job.entryId()));
    }

    /** A poison job (failed {@code max-deliveries} times): ack + delete without handling it again. */
    private void deadLetter(Job job) {
        queue.ack(List.of(job.entryId()));
        metrics.jobDeadLettered();
        log.warn("event=dispatch_job_dead_lettered order_id={} entry_id={} deliveries={} max_deliveries={} "
                + "consumer={} fallback=reconciler", job.orderId(), job.entryId(), job.deliveries(),
                config.maxDeliveries(), name);
    }

    private void succeeded() {
        if (consecutiveFailures > 0) {
            log.info("event=dispatch_consumer_recovered consumer={} after_failures={}", name, consecutiveFailures);
        }
        consecutiveFailures = 0;
    }

    private void failed(RuntimeException e) {
        consecutiveFailures++;
        if (DispatchQueue.isMissingGroup(e)) {
            groupReady = false; // the stream / group vanished (FLUSHDB): recreate it on the next poll
        }
        close();
        if (consecutiveFailures == 1) {
            log.error("event=dispatch_consumer_failed consumer={} type={} consecutive_failures=1", name,
                    e.getClass().getName(), e);
        } else {
            log.warn("event=dispatch_consumer_failed consumer={} type={} consecutive_failures={} "
                    + "stack=logged_on_first_failure", name, e.getClass().getName(), consecutiveFailures);
        }
    }
}
