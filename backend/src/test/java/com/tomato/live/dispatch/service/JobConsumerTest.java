package com.tomato.live.dispatch.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.tomato.live.common.config.AppProperties;
import com.tomato.live.common.config.RedisKeys;
import com.tomato.live.common.redis.RedisCircuitBreaker;
import com.tomato.live.common.redis.RedisUnavailableException;
import com.tomato.live.dispatch.repository.DispatchQueue;
import com.tomato.live.dispatch.repository.DispatchQueue.Job;
import com.tomato.live.events.service.OrderEventLog;
import com.tomato.live.orders.repository.OrderRepository;
import com.tomato.live.riders.repository.LocationStore;
import com.tomato.live.riders.repository.RiderRepository;
import com.tomato.live.riders.service.RiderPresenceService;
import java.sql.SQLTransientConnectionException;
import java.time.Duration;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicLong;
import java.util.random.RandomGenerator;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.InOrder;
import org.mockito.Mockito;
import org.slf4j.LoggerFactory;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.context.properties.source.MapConfigurationPropertySource;
import org.springframework.dao.QueryTimeoutException;
import org.springframework.data.redis.RedisSystemException;
import org.springframework.data.redis.connection.RedisConnection;
import org.springframework.data.redis.core.SetOperations;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.transaction.CannotCreateTransactionException;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * The consumer contract: acknowledge only handled jobs, never crash, back off while Redis is unavailable, never read
 * while the breaker is not CLOSED (and never take its probe), isolate a failing job inside a claimed batch, and
 * dead-letter poison jobs after {@code max-deliveries}.
 */
class JobConsumerTest {

    private DispatchService dispatch;
    private DispatchQueue queue;
    private RedisCircuitBreaker breaker;
    private DispatchMetrics metrics;
    private RedisConnection connection;
    private final AtomicLong clock = new AtomicLong(1_000_000_000L);
    private AppProperties properties;
    private JobConsumer consumer;

    @BeforeEach
    void setUp() {
        dispatch = mock(DispatchService.class);
        queue = mock(DispatchQueue.class);
        breaker = mock(RedisCircuitBreaker.class);
        metrics = new DispatchMetrics();
        connection = mock(RedisConnection.class);
        properties = properties(Map.of());
        when(breaker.state()).thenReturn(RedisCircuitBreaker.State.CLOSED);
        when(queue.claimIdle(anyString(), any(), anyString(), anyInt()))
                .thenReturn(new DispatchQueue.Claimed("0-0", List.of()));
        consumer = consumer(false);
    }

    private static AppProperties properties(Map<String, String> overrides) {
        Map<String, String> map = new HashMap<>();
        map.put("app.jwt.secret", "a-real-jwt-secret-0123456789abcdefghijklmnop");
        map.put("app.webhook.secret", "whsec_test");
        map.put("app.admin.email", "admin@tomato.local");
        map.put("app.admin.password", "pw");
        map.putAll(overrides);
        return new Binder(new MapConfigurationPropertySource(map)).bind("app", AppProperties.class).get();
    }

    private JobConsumer consumer(boolean claimer) {
        return new JobConsumer("c-0", claimer, dispatch, queue, breaker, metrics, () -> connection, clock::get,
                properties.dispatch());
    }

    private static Job job(String id, UUID order, String reason) {
        return new Job(id, order, reason, 1);
    }

    @Test
    void aHandledJobIsAcknowledged() {
        UUID order = UUID.randomUUID();
        when(queue.read(eq(connection), eq("c-0"), eq(1), any())).thenReturn(List.of(job("1-0", order, "READY")));
        when(dispatch.dispatch(order)).thenReturn(DispatchService.Outcome.OFFERED);

        assertThat(consumer.pollOnce()).isEqualTo(JobConsumer.PollOutcome.HANDLED);

        verify(queue).ack(List.of("1-0"));
        verify(queue).read(connection, "c-0", 1, properties.dispatch().readBlock());
        assertThat(metrics.snapshot().jobsHandled()).isEqualTo(1);
    }

    @Test
    void anObsoleteJobIsAlsoAcknowledged() {
        UUID order = UUID.randomUUID();
        when(queue.read(any(), any(), anyInt(), any())).thenReturn(List.of(job("2-0", order, "RETRY")));
        when(dispatch.dispatch(order)).thenReturn(DispatchService.Outcome.OBSOLETE);

        consumer.pollOnce();

        verify(queue).ack(List.of("2-0"));
        assertThat(metrics.snapshot().jobsObsolete()).isEqualTo(1);
    }

    @Test
    void aJobWhoseHandlingFailsIsNotAcknowledgedAndTheConsumerSurvives() {
        UUID order = UUID.randomUUID();
        when(queue.read(any(), any(), anyInt(), any())).thenReturn(List.of(job("3-0", order, "READY")));
        when(dispatch.dispatch(order)).thenThrow(new CannotCreateTransactionException("db down"));

        assertThat(consumer.pollOnce()).isEqualTo(JobConsumer.PollOutcome.FAILED);
        assertThat(consumer.pollOnce()).isEqualTo(JobConsumer.PollOutcome.FAILED);

        verify(queue, never()).ack(any());
        assertThat(metrics.snapshot().jobFailures()).isEqualTo(2);
        assertThat(consumer.consecutiveFailures()).isEqualTo(2);
        verify(connection, times(2)).close(); // a fresh connection after every failure
    }

    @Test
    void afterAFailureTheNextSuccessResetsTheStreak() {
        UUID order = UUID.randomUUID();
        when(queue.read(any(), any(), anyInt(), any())).thenReturn(List.of(job("4-0", order, "READY")));
        when(dispatch.dispatch(order)).thenThrow(new QueryTimeoutException("slow"))
                .thenReturn(DispatchService.Outcome.RETRY_SCHEDULED);

        consumer.pollOnce();
        assertThat(consumer.pollOnce()).isEqualTo(JobConsumer.PollOutcome.HANDLED);

        verify(queue, times(1)).ack(List.of("4-0"));
        assertThat(consumer.consecutiveFailures()).isZero();
    }

    @Test
    void whileTheBreakerIsOpenNothingIsReadOrAcknowledged() {
        when(breaker.state()).thenReturn(RedisCircuitBreaker.State.OPEN);

        assertThat(consumer.pollOnce()).isEqualTo(JobConsumer.PollOutcome.SKIPPED_REDIS_UNAVAILABLE);

        verify(queue, never()).read(any(), any(), anyInt(), any());
        verify(queue, never()).ensureGroup();
        verify(dispatch, never()).dispatch(any());
    }

    /**
     * Review item 1: during HALF_OPEN a consumer used to read a job whose dispatch the breaker then shed, stranding it
     * in the consumer's PEL until a claim (> 10 s). Now nothing is read (or claimed) unless the breaker is CLOSED.
     */
    @Test
    void whileTheBreakerIsHalfOpenNothingIsReadOrClaimed() {
        JobConsumer claimer = consumer(true);
        when(breaker.state()).thenReturn(RedisCircuitBreaker.State.HALF_OPEN);

        assertThat(consumer.pollOnce()).isEqualTo(JobConsumer.PollOutcome.SKIPPED_REDIS_UNAVAILABLE);
        assertThat(claimer.pollOnce()).isEqualTo(JobConsumer.PollOutcome.SKIPPED_REDIS_UNAVAILABLE);

        verify(queue, never()).read(any(), any(), anyInt(), any());
        verify(queue, never()).claimIdle(any(), any(), any(), anyInt());
        verify(queue, never()).ensureGroup();
        verifyNoInteractions(dispatch);
    }

    /**
     * Review item 1, recovery: with a REAL breaker on a fake clock, an open breaker stays OPEN past its cool-down as
     * long as only consumers poll (they never call through the breaker, so they never take the probe), and the
     * presence came-online flush tick (every second, ungated) takes the probe through the real {@link LocationStore}
     * and closes it. Then consumers read again. So gating consumers on "not CLOSED" cannot stall recovery.
     */
    @Test
    void consumersNeverTakeTheHalfOpenProbeAndThePresenceFlushTickClosesTheBreaker() {
        AtomicLong nanos = new AtomicLong(5_000_000_000L);
        RedisCircuitBreaker real = new RedisCircuitBreaker(properties.redisBreaker(), nanos::get,
                RandomGenerator.of("L64X128MixRandom"));
        for (int i = 0; i < properties.redisBreaker().failureThreshold(); i++) {
            assertThatThrownBy(() -> real.call("ping", () -> {
                throw new QueryTimeoutException("redis hangs");
            })).isInstanceOf(RedisUnavailableException.class);
        }
        assertThat(real.state()).isEqualTo(RedisCircuitBreaker.State.OPEN);
        JobConsumer c = new JobConsumer("c-real", true, dispatch, queue, real, metrics, () -> connection, clock::get,
                properties.dispatch());

        nanos.addAndGet(properties.redisBreaker().openFor().plusMillis(1).toNanos()); // cool-down over
        for (int i = 0; i < 5; i++) {
            assertThat(c.pollOnce()).isEqualTo(JobConsumer.PollOutcome.SKIPPED_REDIS_UNAVAILABLE);
        }
        assertThat(real.state()).as("consumers did not take the probe").isEqualTo(RedisCircuitBreaker.State.OPEN);
        assertThat(real.snapshot().probes()).isZero();
        verifyNoInteractions(queue, dispatch);

        // the presence flush tick (real LocationStore over a mocked template) is the probe
        StringRedisTemplate template = mock(StringRedisTemplate.class);
        @SuppressWarnings("unchecked")
        SetOperations<String, String> sets = mock(SetOperations.class);
        when(template.opsForSet()).thenReturn(sets);
        when(sets.pop(RedisKeys.RIDERS_CAME_ONLINE, properties.riders().batchSize())).thenReturn(List.of());
        LocationStore store = new LocationStore(template, real, properties);
        RiderPresenceService presence = new RiderPresenceService(store, mock(RiderRepository.class),
                mock(OrderRepository.class), mock(OrderEventLog.class), mock(TransactionTemplate.class), real,
                properties);

        assertThat(presence.flushTick()).isEqualTo(RiderPresenceService.TickOutcome.RAN);
        assertThat(real.snapshot().probes()).isEqualTo(1);
        assertThat(real.state()).isEqualTo(RedisCircuitBreaker.State.CLOSED);

        when(queue.read(any(), any(), anyInt(), any())).thenReturn(List.of());
        assertThat(c.pollOnce()).isEqualTo(JobConsumer.PollOutcome.IDLE);
        verify(queue).read(connection, "c-real", 1, properties.dispatch().readBlock());
    }

    @Test
    void aMissingGroupIsRecreatedOnTheNextPoll() {
        when(queue.read(any(), any(), anyInt(), any()))
                .thenThrow(new RedisSystemException("NOGROUP No such key 'dispatch:jobs'",
                        new RuntimeException("NOGROUP No such key")))
                .thenReturn(List.of());

        assertThat(consumer.pollOnce()).isEqualTo(JobConsumer.PollOutcome.FAILED);
        assertThat(consumer.pollOnce()).isEqualTo(JobConsumer.PollOutcome.IDLE);

        verify(queue, times(2)).ensureGroup();
    }

    @Test
    void aMalformedEntryIsAcknowledgedWithoutDispatching() {
        when(queue.read(any(), any(), anyInt(), any())).thenReturn(List.of(job("5-0", null, null)));

        consumer.pollOnce();

        verify(queue).ack(List.of("5-0"));
        verify(dispatch, never()).dispatch(any());
    }

    @Test
    void theClaimerReclaimsIdleEntriesAndHandlesThem() {
        UUID order = UUID.randomUUID();
        JobConsumer claimer = consumer(true);
        when(queue.claimIdle(eq("c-0"), eq(Duration.ofSeconds(30)), eq("0-0"), eq(50)))
                .thenReturn(new DispatchQueue.Claimed("0-0", List.of(new Job("6-0", order, "READY", 2))));
        when(queue.read(any(), any(), anyInt(), any())).thenReturn(List.of());
        when(dispatch.dispatch(order)).thenReturn(DispatchService.Outcome.OFFERED);

        assertThat(claimer.pollOnce()).isEqualTo(JobConsumer.PollOutcome.HANDLED);
        verify(queue).ack(List.of("6-0"));
        assertThat(metrics.snapshot().jobsClaimed()).isEqualTo(1);

        // not again before claim-interval
        claimer.pollOnce();
        verify(queue, times(1)).claimIdle(any(), any(), any(), anyInt());
        clock.addAndGet(Duration.ofSeconds(5).toNanos());
        claimer.pollOnce();
        verify(queue, times(2)).claimIdle(any(), any(), any(), anyInt());
    }

    /** Review item 6: the claim COUNT comes from {@code app.dispatch.claim-batch-size}. */
    @Test
    void theClaimBatchSizeComesFromConfig() {
        properties = properties(Map.of("app.dispatch.claim-batch-size", "7"));
        JobConsumer claimer = consumer(true);
        when(queue.read(any(), any(), anyInt(), any())).thenReturn(List.of());

        claimer.pollOnce();

        verify(queue).claimIdle("c-0", Duration.ofSeconds(30), "0-0", 7);
    }

    /**
     * Review item 3: a poison job (delivered more than max-deliveries times) is acknowledged + deleted without being
     * handled again, logged and counted; a job at exactly max-deliveries is still handled.
     */
    @Test
    void aClaimedJobDeliveredMoreThanMaxDeliveriesIsDeadLettered() {
        int max = properties.dispatch().maxDeliveries();
        assertThat(max).isEqualTo(5);
        UUID poison = UUID.randomUUID();
        UUID lastChance = UUID.randomUUID();
        JobConsumer claimer = consumer(true);
        when(queue.claimIdle(any(), any(), any(), anyInt())).thenReturn(new DispatchQueue.Claimed("0-0",
                List.of(new Job("7-0", poison, "READY", max + 1), new Job("8-0", lastChance, "READY", max))));
        when(queue.read(any(), any(), anyInt(), any())).thenReturn(List.of());
        when(dispatch.dispatch(lastChance)).thenReturn(DispatchService.Outcome.OFFERED);

        List<ILoggingEvent> logged = captureLogs(() ->
                assertThat(claimer.pollOnce()).isEqualTo(JobConsumer.PollOutcome.HANDLED));

        verify(dispatch, never()).dispatch(poison);
        verify(queue).ack(List.of("7-0"));
        verify(dispatch).dispatch(lastChance);
        verify(queue).ack(List.of("8-0"));
        assertThat(metrics.snapshot().jobsDeadLettered()).isEqualTo(1);
        List<ILoggingEvent> dead = logged.stream()
                .filter(e -> e.getFormattedMessage().startsWith("event=dispatch_job_dead_lettered ")).toList();
        assertThat(dead).hasSize(1);
        assertThat(dead.getFirst().getLevel()).isEqualTo(Level.WARN);
        assertThat(dead.getFirst().getFormattedMessage()).contains("order_id=" + poison).contains("deliveries=6")
                .contains("max_deliveries=5");
    }

    /**
     * Review item 3: one job failing inside a claimed batch (a problem of that job, not an outage) does not stop the
     * rest of the batch; the failed one stays pending and the poll reports FAILED (backoff), without a new read.
     */
    @Test
    void oneFailingJobInAClaimedBatchDoesNotStopTheRest() {
        UUID bad = UUID.randomUUID();
        UUID ok1 = UUID.randomUUID();
        UUID ok2 = UUID.randomUUID();
        JobConsumer claimer = consumer(true);
        when(queue.claimIdle(any(), any(), any(), anyInt())).thenReturn(new DispatchQueue.Claimed("0-0", List.of(
                new Job("1-1", bad, "READY", 2), new Job("1-2", ok1, "READY", 2), new Job("1-3", ok2, "READY", 2))));
        when(dispatch.dispatch(bad)).thenThrow(new IllegalStateException("bad data for this order"));
        when(dispatch.dispatch(ok1)).thenReturn(DispatchService.Outcome.OFFERED);
        when(dispatch.dispatch(ok2)).thenReturn(DispatchService.Outcome.RETRY_SCHEDULED);

        assertThat(claimer.pollOnce()).isEqualTo(JobConsumer.PollOutcome.FAILED);

        verify(queue, never()).ack(List.of("1-1"));
        verify(queue).ack(List.of("1-2"));
        verify(queue).ack(List.of("1-3"));
        verify(queue, never()).read(any(), any(), anyInt(), any());
        assertThat(metrics.snapshot().jobFailures()).isEqualTo(1);
        assertThat(metrics.snapshot().jobsHandled()).isEqualTo(2);
    }

    /** An outage (DB unavailable) stops the claimed batch: the rest would only wait for the same timeout again. */
    @Test
    void anOutageInAClaimedBatchStopsTheBatch() {
        UUID first = UUID.randomUUID();
        UUID second = UUID.randomUUID();
        JobConsumer claimer = consumer(true);
        when(queue.claimIdle(any(), any(), any(), anyInt())).thenReturn(new DispatchQueue.Claimed("0-0", List.of(
                new Job("2-1", first, "READY", 2), new Job("2-2", second, "READY", 2))));
        when(dispatch.dispatch(first)).thenThrow(new CannotCreateTransactionException("pool exhausted",
                new SQLTransientConnectionException("timeout")));

        assertThat(claimer.pollOnce()).isEqualTo(JobConsumer.PollOutcome.FAILED);

        verify(dispatch, never()).dispatch(second);
        verify(queue, never()).ack(any());
    }

    @Test
    void outagesAreToldApartFromJobProblems() {
        assertThat(JobConsumer.isOutage(new CannotCreateTransactionException("x"))).isTrue();
        assertThat(JobConsumer.isOutage(new RuntimeException("wrapped",
                new SQLTransientConnectionException("pool")))).isTrue();
        assertThat(JobConsumer.isOutage(new QueryTimeoutException("slow"))).isTrue();
        assertThat(JobConsumer.isOutage(new RedisUnavailableException("dispatch", true, 1, null))).isTrue();
        assertThat(JobConsumer.isOutage(new IllegalStateException("bug"))).isFalse();
        assertThat(JobConsumer.isOutage(new NullPointerException())).isFalse();
    }

    @Test
    void backoffDoublesUpToTwoSecondsByDefault() {
        Duration initial = properties.dispatch().consumerBackoffInitial();
        Duration max = properties.dispatch().consumerBackoffMax();
        assertThat(JobConsumer.backoff(1, initial, max)).isEqualTo(Duration.ofMillis(100));
        assertThat(JobConsumer.backoff(2, initial, max)).isEqualTo(Duration.ofMillis(200));
        assertThat(JobConsumer.backoff(5, initial, max)).isEqualTo(Duration.ofMillis(1_600));
        assertThat(JobConsumer.backoff(6, initial, max)).isEqualTo(Duration.ofSeconds(2));
        assertThat(JobConsumer.backoff(50, initial, max)).isEqualTo(Duration.ofSeconds(2));
    }

    /** Review item 6: the backoff bounds come from config. */
    @Test
    void backoffBoundsComeFromConfig() {
        properties = properties(Map.of("app.dispatch.consumer-backoff-initial", "50ms",
                "app.dispatch.consumer-backoff-max", "300ms"));
        JobConsumer c = consumer(false);
        when(queue.read(any(), any(), anyInt(), any())).thenThrow(new IllegalStateException("x"));

        c.pollOnce();
        assertThat(c.backoff()).isEqualTo(Duration.ofMillis(50));
        c.pollOnce();
        c.pollOnce();
        assertThat(c.backoff()).isEqualTo(Duration.ofMillis(200));
        c.pollOnce();
        c.pollOnce();
        assertThat(c.backoff()).isEqualTo(Duration.ofMillis(300));
    }

    /** Review item 7: a clean stop closes the connection, then removes the consumer from the group (if idle). */
    @Test
    void retiringClosesTheConnectionThenRemovesTheConsumerAndNeverThrows() {
        when(queue.read(any(), any(), anyInt(), any())).thenReturn(List.of());
        consumer.pollOnce(); // opens the connection
        when(queue.removeConsumerIfIdle("c-0")).thenReturn(1L);

        consumer.retire();

        InOrder order = Mockito.inOrder(connection, queue);
        order.verify(connection).close();
        order.verify(queue).removeConsumerIfIdle("c-0");

        when(queue.removeConsumerIfIdle("c-0")).thenThrow(new RedisUnavailableException("x", true, 1, null));
        consumer.retire(); // logged, not thrown
    }

    private static List<ILoggingEvent> captureLogs(Runnable action) {
        Logger logger = (Logger) LoggerFactory.getLogger(JobConsumer.class);
        ListAppender<ILoggingEvent> appender = new ListAppender<>();
        appender.start();
        logger.addAppender(appender);
        try {
            action.run();
        } finally {
            logger.detachAppender(appender);
        }
        return appender.list;
    }
}
