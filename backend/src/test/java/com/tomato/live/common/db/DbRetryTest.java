package com.tomato.live.common.db;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.tomato.live.common.config.AppProperties;
import java.sql.SQLException;
import java.sql.SQLTransientConnectionException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.hibernate.exception.JDBCConnectionException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.transaction.CannotCreateTransactionException;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/** CONTEXT.md D14: critical writes retry only on a pool-acquisition timeout, a bounded number of times. */
@ExtendWith(OutputCaptureExtension.class)
class DbRetryTest {

    private static final int MAX_ATTEMPTS = 4;

    private final DbRetry retry =
            new DbRetry(new AppProperties.CriticalRetry(MAX_ATTEMPTS, Duration.ofMillis(1), Duration.ofMillis(2)));

    /** What a @Transactional call throws when Hikari times out: Spring → Hibernate → Hikari. */
    private static RuntimeException poolTimeout() {
        return new CannotCreateTransactionException("Could not open JPA EntityManager for transaction",
                new JDBCConnectionException("Unable to acquire JDBC Connection",
                        new SQLTransientConnectionException("HikariPool-1 - Connection is not available")));
    }

    @Test
    void poolTimeoutIsRetriedUntilTheCallSucceeds() {
        AtomicInteger calls = new AtomicInteger();

        String result = retry.critical("test", () -> {
            if (calls.incrementAndGet() < 3) {
                throw poolTimeout();
            }
            return "ok";
        });

        assertThat(result).isEqualTo("ok");
        assertThat(calls).hasValue(3);
    }

    @Test
    void timeoutWrappedOnlyAsDataAccessResourceFailureIsAlsoRetried() {
        AtomicInteger calls = new AtomicInteger();

        String result = retry.critical("test", () -> {
            if (calls.incrementAndGet() == 1) {
                throw new DataAccessResourceFailureException("no connection",
                        new SQLTransientConnectionException("timeout"));
            }
            return "ok";
        });

        assertThat(result).isEqualTo("ok");
        assertThat(calls).hasValue(2);
    }

    @Test
    void stopsAtMaxAttemptsAndRethrowsTheLastTimeoutUnchanged() {
        AtomicInteger calls = new AtomicInteger();
        RuntimeException[] last = new RuntimeException[1];

        assertThatThrownBy(() -> retry.critical("test", () -> {
            calls.incrementAndGet();
            last[0] = poolTimeout();
            throw last[0];
        })).isSameAs(last[0]);

        assertThat(calls).hasValue(MAX_ATTEMPTS);
    }

    @Test
    void otherExceptionsAreNeverRetried() {
        RuntimeException[] others = {
                new IllegalStateException("boom"),
                new DataIntegrityViolationException("duplicate key"),
                // A connection failure that is not a pool-acquisition timeout (e.g. Postgres down, SQLSTATE 08001).
                new DataAccessResourceFailureException("refused", new SQLException("Connection refused", "08001")),
        };
        for (RuntimeException other : others) {
            AtomicInteger calls = new AtomicInteger();

            assertThatThrownBy(() -> retry.critical("test", () -> {
                calls.incrementAndGet();
                throw other;
            })).isSameAs(other);

            assertThat(calls).as(other.toString()).hasValue(1);
        }
    }

    /**
     * D14 schedule: the sleep before retry n is jittered within [b/2, b] where b starts at initial-backoff,
     * doubles, and is capped at max-backoff; no sleep after the last attempt. Read from the WARN lines DbRetry
     * writes (the sleeps themselves are not observable without a clock hook). Tiny backoffs: 8 ms → cap 20 ms.
     */
    @Test
    void backoffDoublesIsCappedAndOnlyEverShortenedByJitter(CapturedOutput output) {
        DbRetry capped = new DbRetry(new AppProperties.CriticalRetry(5, Duration.ofMillis(8), Duration.ofMillis(20)));
        String op = "backoff_" + System.nanoTime();
        AtomicInteger calls = new AtomicInteger();

        assertThatThrownBy(() -> capped.critical(op, () -> {
            calls.incrementAndGet();
            throw poolTimeout();
        })).hasRootCauseInstanceOf(SQLTransientConnectionException.class);

        assertThat(calls).hasValue(5);
        Matcher m = Pattern.compile("event=db_retry op=" + op + " attempt=(\\d+) max_attempts=5 next_in_ms=(\\d+)")
                .matcher(output.getAll());
        List<long[]> sleeps = new ArrayList<>();
        while (m.find()) {
            sleeps.add(new long[] {Long.parseLong(m.group(1)), Long.parseLong(m.group(2))});
        }
        long[] ceilings = {8, 16, 20, 20}; // before attempts 2..5
        assertThat(sleeps).as("one WARN per retry, none after the last attempt").hasSize(ceilings.length);
        for (int i = 0; i < ceilings.length; i++) {
            assertThat(sleeps.get(i)[0]).as("attempt").isEqualTo(i + 1L);
            assertThat(sleeps.get(i)[1]).as("sleep before attempt %d", i + 2).isBetween(ceilings[i] / 2, ceilings[i]);
        }
        assertThat(output.getAll()).contains("event=db_retry_exhausted op=" + op + " attempts=5");
    }

    @Test
    void aSingleAttemptPolicyNeverSleepsOrRetries(CapturedOutput output) {
        DbRetry once = new DbRetry(new AppProperties.CriticalRetry(1, Duration.ofSeconds(10), Duration.ofSeconds(10)));
        String op = "once_" + System.nanoTime();
        AtomicInteger calls = new AtomicInteger();
        RuntimeException timeout = poolTimeout();
        long start = System.nanoTime();

        assertThatThrownBy(() -> once.critical(op, () -> {
            calls.incrementAndGet();
            throw timeout;
        })).isSameAs(timeout);

        assertThat(calls).hasValue(1);
        assertThat(Duration.ofNanos(System.nanoTime() - start)).isLessThan(Duration.ofSeconds(5)); // no 10 s sleep
        assertThat(output.getAll()).doesNotContain("event=db_retry op=" + op)
                .contains("event=db_retry_exhausted op=" + op + " attempts=1");
    }

    @Test
    void successOnTheFirstAttemptLogsNothing(CapturedOutput output) {
        String op = "quiet_" + System.nanoTime();

        assertThat(retry.critical(op, () -> "ok")).isEqualTo("ok");

        assertThat(output.getAll()).doesNotContain(op);
    }

    @Test
    void refusesToRunInsideAnOpenTransaction() {
        AtomicInteger calls = new AtomicInteger();
        TransactionSynchronizationManager.setActualTransactionActive(true);
        try {
            assertThatThrownBy(() -> retry.critical("test", calls::incrementAndGet))
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("op=test");
        } finally {
            TransactionSynchronizationManager.setActualTransactionActive(false);
        }
        assertThat(calls).hasValue(0);
    }

    @Test
    void interruptedBackoffGivesUpAndKeepsTheInterruptFlag() {
        DbRetry slow = new DbRetry(new AppProperties.CriticalRetry(5, Duration.ofSeconds(10), Duration.ofSeconds(10)));
        AtomicInteger calls = new AtomicInteger();
        RuntimeException timeout = poolTimeout();
        Thread.currentThread().interrupt();
        try {
            assertThatThrownBy(() -> slow.critical("test", () -> {
                calls.incrementAndGet();
                throw timeout;
            })).isSameAs(timeout);
            assertThat(Thread.currentThread().isInterrupted()).isTrue();
        } finally {
            Thread.interrupted(); // clear for the next test
        }
        assertThat(calls).hasValue(1);
    }

    @Test
    void jitterStaysBetweenHalfAndFullBackoff() {
        for (int i = 0; i < 1_000; i++) {
            assertThat(DbRetry.jittered(Duration.ofMillis(200))).isBetween(100L, 200L);
        }
        assertThat(DbRetry.jittered(Duration.ZERO)).isZero();
        assertThat(DbRetry.jittered(Duration.ofMillis(1))).isBetween(0L, 1L);
    }

    @Test
    void causeChainWalkFindsTheTimeoutAndSurvivesCycles() {
        SQLTransientConnectionException timeout = new SQLTransientConnectionException("timeout");
        assertThat(found(timeout)).isSameAs(timeout);
        assertThat(found(new RuntimeException(new RuntimeException(new RuntimeException(timeout)))))
                .isSameAs(timeout);
        assertThat(found(null)).isNull();
        assertThat(found(new SQLException("other"))).isNull();

        RuntimeException a = new RuntimeException("a");
        RuntimeException b = new RuntimeException("b", a);
        a.initCause(b); // a → b → a
        assertThat(found(a)).isNull();
    }

    @Test
    void invalidRetrySettingsFailStartup() {
        assertThatThrownBy(() -> new AppProperties.CriticalRetry(0, Duration.ZERO, Duration.ZERO))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("max-attempts");
        assertThatThrownBy(() -> new AppProperties.CriticalRetry(1, Duration.ofMillis(-1), Duration.ZERO))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("initial-backoff");
        assertThatThrownBy(() -> new AppProperties.CriticalRetry(1, Duration.ofSeconds(2), Duration.ofSeconds(1)))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("max-backoff");
    }

    /** Typed as Throwable: SQLException is Iterable, which makes assertThat(SQLException) ambiguous. */
    private static Throwable found(Throwable ex) {
        return DbRetry.poolAcquisitionTimeout(ex);
    }
}
