package com.tomato.live.common.redis;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.tomato.live.common.config.AppProperties;
import com.tomato.live.common.error.ErrorCode;
import com.tomato.live.common.redis.RedisCircuitBreaker.State;
import java.time.Duration;
import java.util.HashSet;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.ArrayList;
import java.util.List;
import java.util.random.RandomGenerator;
import org.junit.jupiter.api.Test;
import org.springframework.dao.QueryTimeoutException;
import org.springframework.data.redis.RedisConnectionFailureException;
import org.springframework.data.redis.RedisSystemException;

/** State machine of the Redis circuit breaker (D18) on a fake monotonic clock. */
class RedisCircuitBreakerTest {

    private static final AppProperties.RedisBreaker CONFIG =
            new AppProperties.RedisBreaker(3, Duration.ofSeconds(5), Duration.ofSeconds(1), Duration.ofSeconds(5));

    private final AtomicLong nanos = new AtomicLong(1_000_000_000L);
    private final RedisCircuitBreaker breaker = new RedisCircuitBreaker(CONFIG, nanos::get, RandomGenerator.of("L64X128MixRandom"));
    private final AtomicInteger redisCalls = new AtomicInteger();

    private void advance(Duration d) {
        nanos.addAndGet(d.toNanos());
    }

    private String ok() {
        return breaker.call("ping", () -> {
            redisCalls.incrementAndGet();
            return "OK";
        });
    }

    private void fail(RuntimeException e) {
        assertThatThrownBy(() -> breaker.call("ping", () -> {
            redisCalls.incrementAndGet();
            throw e;
        })).isInstanceOfSatisfying(RedisUnavailableException.class, ex -> {
            assertThat(ex.shed()).isFalse();
            assertThat(ex.getCause()).isSameAs(e);
        });
    }

    private void assertShed() {
        int before = redisCalls.get();
        assertThatThrownBy(this::ok).isInstanceOfSatisfying(RedisUnavailableException.class, ex -> {
            assertThat(ex.shed()).isTrue();
            assertThat(ex.code()).isEqualTo(ErrorCode.SERVICE_UNAVAILABLE);
            assertThat(ex.retryAfterSeconds()).isBetween(1, 5);
            assertThat(ex.details()).containsEntry("retry_after_s", ex.retryAfterSeconds());
        });
        assertThat(redisCalls.get()).as("a shed call never reaches Redis").isEqualTo(before);
    }

    private void openIt() {
        for (int i = 0; i < 3; i++) {
            fail(new QueryTimeoutException("timeout"));
        }
        assertThat(breaker.state()).isEqualTo(State.OPEN);
    }

    @Test
    void closedPassesCallsThroughAndASuccessResetsTheFailureCount() {
        assertThat(ok()).isEqualTo("OK");
        fail(new QueryTimeoutException("t"));
        fail(new QueryTimeoutException("t"));
        assertThat(breaker.snapshot().consecutiveFailures()).isEqualTo(2);
        ok();
        assertThat(breaker.snapshot().consecutiveFailures()).isZero();
        fail(new QueryTimeoutException("t"));
        fail(new QueryTimeoutException("t"));
        assertThat(breaker.state()).as("not consecutive: still closed").isEqualTo(State.CLOSED);
    }

    @Test
    void opensAfterNConsecutiveFailuresOfAnyRedisKind() {
        fail(new QueryTimeoutException("command timed out"));
        fail(new RedisConnectionFailureException("refused"));
        assertThat(breaker.state()).isEqualTo(State.CLOSED);
        fail(new RedisSystemException("err", new io.lettuce.core.RedisCommandTimeoutException("x")));
        assertThat(breaker.state()).isEqualTo(State.OPEN);
        assertThat(breaker.snapshot().opens()).isEqualTo(1);
        assertThat(breaker.snapshot().failures()).isEqualTo(3);
    }

    @Test
    void openShedsWithoutTouchingRedisUntilTheCoolDownEnds() {
        openIt();
        for (int i = 0; i < 10; i++) {
            assertShed();
        }
        advance(Duration.ofMillis(4_999));
        assertShed();
        assertThat(breaker.snapshot().shed()).isEqualTo(11);
        assertThat(breaker.snapshot().shedByOperation()).containsEntry("ping", 11L);
    }

    @Test
    void halfOpenProbeSuccessClosesAndStartsTheRecoveryGrace() {
        openIt();
        advance(Duration.ofSeconds(61)); // the start-up grace is over
        assertThat(breaker.inRecoveryGrace(Duration.ofSeconds(60))).isFalse();
        advance(Duration.ofSeconds(5));

        assertThat(ok()).as("the probe reaches Redis").isEqualTo("OK");
        assertThat(breaker.state()).isEqualTo(State.CLOSED);
        assertThat(breaker.snapshot().probes()).isEqualTo(1);
        assertThat(breaker.inRecoveryGrace(Duration.ofSeconds(60))).isTrue();
        advance(Duration.ofSeconds(59));
        assertThat(breaker.inRecoveryGrace(Duration.ofSeconds(60))).isTrue();
        advance(Duration.ofSeconds(1));
        assertThat(breaker.inRecoveryGrace(Duration.ofSeconds(60))).isFalse();
        assertThat(ok()).isEqualTo("OK");
    }

    @Test
    void halfOpenProbeFailureReopensForAnotherCoolDown() {
        openIt();
        advance(Duration.ofSeconds(5));
        fail(new QueryTimeoutException("still down"));
        assertThat(breaker.state()).isEqualTo(State.OPEN);
        assertThat(breaker.snapshot().opens()).isEqualTo(2);
        advance(Duration.ofSeconds(4));
        assertShed();
        advance(Duration.ofSeconds(1));
        assertThat(ok()).isEqualTo("OK");
        assertThat(breaker.state()).isEqualTo(State.CLOSED);
        assertThat(breaker.snapshot().probes()).isEqualTo(2);
    }

    @Test
    void onlyOneProbeAtATimeOthersAreShed() throws Exception {
        openIt();
        advance(Duration.ofSeconds(5));
        CountDownLatch probeEntered = new CountDownLatch(1);
        CountDownLatch releaseProbe = new CountDownLatch(1);
        ExecutorService pool = Executors.newFixedThreadPool(9);
        try {
            Future<String> probe = pool.submit(() -> breaker.call("ping", () -> {
                probeEntered.countDown();
                await(releaseProbe);
                return "probe";
            }));
            assertThat(probeEntered.await(5, TimeUnit.SECONDS)).isTrue();
            assertThat(breaker.state()).isEqualTo(State.HALF_OPEN);

            CountDownLatch start = new CountDownLatch(1);
            List<Future<Boolean>> others = new ArrayList<>();
            for (int i = 0; i < 8; i++) {
                others.add(pool.submit(() -> {
                    start.await();
                    try {
                        ok();
                        return false;
                    } catch (RedisUnavailableException e) {
                        return e.shed();
                    }
                }));
            }
            start.countDown();
            for (Future<Boolean> f : others) {
                assertThat(f.get(5, TimeUnit.SECONDS)).as("shed while the probe is in flight").isTrue();
            }
            releaseProbe.countDown();
            assertThat(probe.get(5, TimeUnit.SECONDS)).isEqualTo("probe");
            assertThat(breaker.state()).isEqualTo(State.CLOSED);
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void nonRedisExceptionsPassThroughAndDoNotCount() {
        for (int i = 0; i < 10; i++) {
            assertThatThrownBy(() -> breaker.call("ping", () -> {
                throw new IllegalArgumentException("ours");
            })).isInstanceOf(IllegalArgumentException.class);
        }
        assertThat(breaker.state()).isEqualTo(State.CLOSED);
        assertThat(breaker.snapshot().failures()).isZero();
    }

    @Test
    void aNonRedisExceptionInTheProbeStillClosesTheBreaker() {
        openIt();
        advance(Duration.ofSeconds(5));
        assertThatThrownBy(() -> breaker.call("ping", () -> {
            throw new IllegalStateException("parse error after Redis answered");
        })).isInstanceOf(IllegalStateException.class);
        assertThat(breaker.state()).isEqualTo(State.CLOSED);
    }

    /**
     * Review fix: a HALF_OPEN probe that throws an Error used to skip both onSuccess and onFailure, leaking the
     * probe permit: the breaker then stayed HALF_OPEN with "probe in flight" forever and shed every call.
     */
    @Test
    void anErrorThrownByTheProbeReopensTheBreakerAndANewProbeIsAllowedAfterTheCoolDown() {
        openIt();
        advance(Duration.ofSeconds(5));
        Error boom = new StackOverflowError("simulated");

        assertThatThrownBy(() -> breaker.call("ping", () -> {
            redisCalls.incrementAndGet();
            throw boom;
        })).as("the Error is rethrown unchanged, not wrapped into a 503").isSameAs(boom);

        assertThat(breaker.state()).as("not stuck HALF_OPEN").isEqualTo(State.OPEN);
        assertThat(breaker.snapshot().opens()).isEqualTo(2);
        assertThat(breaker.snapshot().failures()).as("3 to open + the failed probe").isEqualTo(4);
        assertShed(); // a fresh cool-down started with the failed probe
        advance(Duration.ofMillis(4_999));
        assertShed();
        advance(Duration.ofMillis(1));
        assertThat(ok()).as("a new probe is let through after the cool-down").isEqualTo("OK");
        assertThat(breaker.state()).isEqualTo(State.CLOSED);
        assertThat(breaker.snapshot().probes()).isEqualTo(2);
    }

    @Test
    void errorsWhileClosedCountAsConsecutiveFailuresAndAreRethrown() {
        for (int i = 0; i < 3; i++) {
            AssertionError boom = new AssertionError("simulated " + i);
            assertThatThrownBy(() -> breaker.call("ping", () -> {
                throw boom;
            })).isSameAs(boom);
        }
        assertThat(breaker.state()).isEqualTo(State.OPEN);
        assertThat(breaker.snapshot().failures()).isEqualTo(3);
        assertShed();
    }

    /** What Spring Data Redis throws for an error reply (LettuceExceptionConverter): RedisSystemException(cause). */
    private static RedisSystemException reply(RuntimeException lettuce) {
        return new RedisSystemException("Error in execution", lettuce);
    }

    @Test
    void aLuaRuntimeErrorOrABadArgumentNeverOpensTheBreakerAndIsRethrownUnchanged() {
        List<RuntimeException> answered = List.of(
                reply(new io.lettuce.core.RedisCommandExecutionException(
                        "ERR user_script:12: Script attempted to access nonexistent global variable 'x'")),
                reply(new io.lettuce.core.RedisCommandExecutionException(
                        "ERR Error running script (call to f_abc): @user_script:3: bad argument #1 to 'tonumber'")),
                reply(new io.lettuce.core.RedisCommandExecutionException(
                        "WRONGTYPE Operation against a key holding the wrong kind of value")),
                reply(new io.lettuce.core.RedisCommandExecutionException("ERR value is not a valid float")),
                reply(new io.lettuce.core.RedisNoScriptException("NOSCRIPT No matching script")),
                new RedisSystemException("Redis command interrupted",
                        new io.lettuce.core.RedisCommandInterruptedException(new InterruptedException())));
        for (int round = 0; round < 3; round++) { // 18 calls, threshold 3: would have opened 6 times
            for (RuntimeException e : answered) {
                assertThatThrownBy(() -> breaker.call("ping", () -> {
                    redisCalls.incrementAndGet();
                    throw e;
                })).as("rethrown unchanged (→ 500 INTERNAL_ERROR), not a 503").isSameAs(e)
                        .isNotInstanceOf(RedisUnavailableException.class);
            }
        }
        assertThat(breaker.state()).isEqualTo(State.CLOSED);
        assertThat(breaker.snapshot().failures()).isZero();
        assertThat(breaker.snapshot().opens()).isZero();
        assertThat(ok()).as("the next call still reaches Redis").isEqualTo("OK");
        assertThat(redisCalls.get()).isEqualTo(19);
    }

    @Test
    void aScriptErrorBetweenTimeoutsResetsTheConsecutiveCount() {
        fail(new QueryTimeoutException("t"));
        fail(new QueryTimeoutException("t"));
        assertThatThrownBy(() -> breaker.call("ping", () -> {
            throw reply(new io.lettuce.core.RedisCommandExecutionException("ERR user_script:1: boom"));
        })).isInstanceOf(RedisSystemException.class);
        fail(new QueryTimeoutException("t"));
        assertThat(breaker.state()).as("Redis answered in between: not consecutive").isEqualTo(State.CLOSED);
    }

    @Test
    void aScriptErrorInTheHalfOpenProbeClosesTheBreaker() {
        openIt();
        advance(Duration.ofSeconds(5));
        RedisSystemException scriptError = reply(new io.lettuce.core.RedisCommandExecutionException("ERR user_script:1: boom"));
        assertThatThrownBy(() -> breaker.call("ping", () -> {
            throw scriptError;
        })).isSameAs(scriptError);
        assertThat(breaker.state()).as("Redis answered the probe").isEqualTo(State.CLOSED);
    }

    @Test
    void connectionFailuresTimeoutsAndNotNowRepliesEachCountAsFailures() {
        List<RuntimeException> unavailable = List.of(
                new RedisConnectionFailureException("Unable to connect to Redis"),
                new QueryTimeoutException("Redis command timed out"),
                new RedisSystemException("x", new io.lettuce.core.RedisConnectionException("refused")),
                new RedisSystemException("x", new io.lettuce.core.RedisCommandTimeoutException("timed out")),
                new RedisSystemException("x", new java.util.concurrent.TimeoutException("t")),
                new RedisConnectionFailureException("x", new java.net.ConnectException("Connection refused")),
                new RedisSystemException("x", new java.io.UncheckedIOException(
                        new java.io.IOException("Connection reset by peer"))),
                reply(new io.lettuce.core.RedisLoadingException("LOADING Redis is loading the dataset in memory")),
                reply(new io.lettuce.core.RedisBusyException("BUSY Redis is busy running a script")),
                reply(new io.lettuce.core.RedisReadOnlyException("READONLY You can't write against a read only replica")));
        for (RuntimeException e : unavailable) {
            assertThat(RedisCircuitBreaker.isRedisFailure(e)).as("%s", e.getCause() == null ? e : e.getCause())
                    .isTrue();
        }
        fail(unavailable.get(7));
        fail(unavailable.get(8));
        fail(unavailable.get(9));
        assertThat(breaker.state()).isEqualTo(State.OPEN);
    }

    @Test
    void retryAfterIsJitteredWithinTheConfiguredRange() {
        RedisCircuitBreaker real = new RedisCircuitBreaker(CONFIG, nanos::get, RandomGenerator.getDefault());
        Set<Integer> seen = new HashSet<>();
        for (int i = 0; i < 2_000; i++) {
            int s = real.retryAfterSeconds();
            assertThat(s).isBetween(1, 5);
            seen.add(s);
        }
        assertThat(seen).as("every value in [1, 5] occurs").containsExactlyInAnyOrder(1, 2, 3, 4, 5);

        RedisCircuitBreaker fixed = new RedisCircuitBreaker(
                new AppProperties.RedisBreaker(1, Duration.ofSeconds(1), Duration.ofSeconds(2), Duration.ofSeconds(2)),
                nanos::get, RandomGenerator.getDefault());
        assertThat(fixed.retryAfterSeconds()).isEqualTo(2);
    }

    @Test
    void processStartAndARedisRestartStartARecoveryGrace() {
        Duration window = Duration.ofSeconds(60);
        assertThat(breaker.inRecoveryGrace(window)).as("process start").isTrue();
        advance(Duration.ofSeconds(60));
        assertThat(breaker.inRecoveryGrace(window)).isFalse();

        breaker.observeRunId("run-a");
        assertThat(breaker.inRecoveryGrace(window)).as("first run_id is the baseline").isFalse();
        breaker.observeRunId("run-a");
        breaker.observeRunId(null);
        breaker.observeRunId(" ");
        assertThat(breaker.inRecoveryGrace(window)).isFalse();

        breaker.observeRunId("run-b");
        assertThat(breaker.inRecoveryGrace(window)).as("Redis restarted").isTrue();
        advance(Duration.ofSeconds(60));
        assertThat(breaker.inRecoveryGrace(window)).isFalse();
    }

    @Test
    void invalidConfigurationIsRejected() {
        assertThatThrownBy(() -> new AppProperties.RedisBreaker(0, Duration.ofSeconds(5), Duration.ofSeconds(1),
                Duration.ofSeconds(5))).hasMessageContaining("failure-threshold");
        assertThatThrownBy(() -> new AppProperties.RedisBreaker(5, Duration.ZERO, Duration.ofSeconds(1),
                Duration.ofSeconds(5))).hasMessageContaining("open-for");
        assertThatThrownBy(() -> new AppProperties.RedisBreaker(5, Duration.ofSeconds(5), Duration.ZERO,
                Duration.ofSeconds(5))).hasMessageContaining("retry-after-min");
        assertThatThrownBy(() -> new AppProperties.RedisBreaker(5, Duration.ofSeconds(5), Duration.ofMillis(1500),
                Duration.ofSeconds(5))).hasMessageContaining("retry-after-min");
        assertThatThrownBy(() -> new AppProperties.RedisBreaker(5, Duration.ofSeconds(5), Duration.ofSeconds(3),
                Duration.ofSeconds(2))).hasMessageContaining("retry-after-max");
    }

    private static void await(CountDownLatch latch) {
        try {
            latch.await(5, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
