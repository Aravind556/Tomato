package com.tomato.live.common.db;

import com.tomato.live.common.config.AppProperties;
import java.sql.SQLTransientConnectionException;
import java.time.Duration;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.Set;
import java.util.concurrent.ThreadLocalRandom;
import java.util.function.Supplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/**
 * Retry of critical writes when the DB pool had no connection to hand out (CONTEXT.md D14).
 *
 * <p>Wrap the call to a {@code @Transactional} service method from OUTSIDE (e.g. in the controller), so every
 * attempt starts a fresh transaction: {@code dbRetry.critical("order_create", () -> service.create(...))}.
 * Only a pool-acquisition timeout ({@link SQLTransientConnectionException} anywhere in the cause chain) is
 * retried; it happens before anything is written, and the wrapped writes are idempotent or conditional.
 * Every other exception, and the last timeout, propagates unchanged (the timeout becomes 503
 * SERVICE_UNAVAILABLE in GlobalExceptionHandler).
 *
 * <p><b>Precondition (what makes a retry safe):</b> the action is ONE {@code @Transactional} call that takes
 * its single connection when the transaction begins. No {@code REQUIRES_NEW} inside it and no DB work in an
 * afterCommit hook (D13): a second acquisition that times out AFTER the commit would make this helper re-run
 * a write that already happened.
 */
@Component
public class DbRetry {

    private static final Logger log = LoggerFactory.getLogger(DbRetry.class);

    private final AppProperties.CriticalRetry policy;

    @Autowired
    public DbRetry(AppProperties properties) {
        this(properties.db().criticalRetry());
    }

    DbRetry(AppProperties.CriticalRetry policy) {
        this.policy = policy;
    }

    /**
     * Runs {@code action}, retrying only on a pool-acquisition timeout, up to {@code max-attempts} in total.
     *
     * @throws IllegalStateException if called inside an open transaction (a retry there would reuse the
     *                               failed transaction instead of starting a fresh one)
     */
    public <T> T critical(String op, Supplier<T> action) {
        if (TransactionSynchronizationManager.isActualTransactionActive()) {
            throw new IllegalStateException("DbRetry.critical must wrap the transaction from outside, op=" + op);
        }
        Duration backoff = policy.initialBackoff();
        for (int attempt = 1; ; attempt++) {
            try {
                return action.get();
            } catch (RuntimeException ex) {
                if (poolAcquisitionTimeout(ex) == null) {
                    throw ex;
                }
                if (attempt >= policy.maxAttempts()) {
                    log.warn("event=db_retry_exhausted op={} attempts={}", op, attempt);
                    throw ex;
                }
                long sleepMs = jittered(backoff);
                log.warn("event=db_retry op={} attempt={} max_attempts={} next_in_ms={}", op, attempt,
                        policy.maxAttempts(), sleepMs);
                if (!sleep(sleepMs)) {
                    throw ex;
                }
                backoff = min(backoff.multipliedBy(2), policy.maxBackoff());
            }
        }
    }

    /**
     * The pool-acquisition timeout ({@link SQLTransientConnectionException}, thrown by Hikari) somewhere in the
     * cause chain, or {@code null}. Spring / Hibernate wrap it (CannotCreateTransactionException,
     * DataAccessResourceFailureException, JDBCConnectionException, ...), so the chain is walked instead of
     * matching wrapper types. Cycle-safe.
     */
    public static SQLTransientConnectionException poolAcquisitionTimeout(Throwable ex) {
        Set<Throwable> seen = Collections.newSetFromMap(new IdentityHashMap<>());
        for (Throwable t = ex; t != null && seen.add(t); t = t.getCause()) {
            if (t instanceof SQLTransientConnectionException timeout) {
                return timeout;
            }
        }
        return null;
    }

    /**
     * "Equal jitter", subtract-only: a random delay in [backoff / 2, backoff]. It spreads retrying requests out
     * but never sleeps longer than the backoff, so the worst-case total (D14, ~28 s by default) holds.
     */
    static long jittered(Duration backoff) {
        long ms = backoff.toMillis();
        long half = ms / 2;
        return half + ThreadLocalRandom.current().nextLong(ms - half + 1);
    }

    private static Duration min(Duration a, Duration b) {
        return a.compareTo(b) <= 0 ? a : b;
    }

    /** False if interrupted (the flag is restored and the caller gives up). */
    private static boolean sleep(long ms) {
        if (ms <= 0) {
            return true;
        }
        try {
            Thread.sleep(ms);
            return true;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        }
    }
}
