package com.tomato.live.dispatch.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.tomato.live.common.redis.RedisCircuitBreaker;
import com.tomato.live.common.redis.RedisUnavailableException;
import com.tomato.live.dispatch.repository.DispatchQueue;
import com.tomato.live.dispatch.repository.DispatchQueue.Trigger;
import java.time.Duration;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/**
 * Review item 5: post-commit dispatch side effects. One script call per batch, nothing before commit, nothing while the
 * Redis breaker is not CLOSED, one WARN per skipped / failed batch with the job count, one INFO on recovery.
 */
class DispatchEnqueuerTest {

    private final DispatchQueue queue = mock(DispatchQueue.class);
    private final RedisCircuitBreaker breaker = mock(RedisCircuitBreaker.class);
    private final DispatchEnqueuer enqueuer = new DispatchEnqueuer(queue, breaker);
    private final Logger logger = (Logger) LoggerFactory.getLogger(DispatchEnqueuer.class);
    private final ListAppender<ILoggingEvent> logs = new ListAppender<>();

    @BeforeEach
    void setUp() {
        when(breaker.state()).thenReturn(RedisCircuitBreaker.State.CLOSED);
        logs.start();
        logger.addAppender(logs);
    }

    @AfterEach
    void tearDown() {
        logger.detachAppender(logs);
        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.clearSynchronization();
        }
    }

    @Test
    void withoutATransactionTheBatchIsEnqueuedAtOnceInOneCall() {
        List<UUID> ids = List.of(UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID());

        enqueuer.enqueueAfterCommit(ids, Trigger.OFFER_EXPIRED);

        verify(queue, times(1)).enqueueAll(ids, Trigger.OFFER_EXPIRED);
    }

    @Test
    void insideATransactionNothingHappensBeforeCommit() {
        TransactionSynchronizationManager.initSynchronization();
        UUID order = UUID.randomUUID();

        enqueuer.enqueueAfterCommit(order, Trigger.OFFER_DECLINED);
        enqueuer.scheduleRetryAfterCommit(order, Duration.ofSeconds(5));
        verify(queue, never()).enqueueAll(any(), any());
        verify(queue, never()).scheduleRetry(any(), any());

        List<TransactionSynchronization> syncs = TransactionSynchronizationManager.getSynchronizations();
        TransactionSynchronizationManager.clearSynchronization();
        syncs.forEach(TransactionSynchronization::afterCommit);

        verify(queue).enqueueAll(List.of(order), Trigger.OFFER_DECLINED);
        verify(queue).scheduleRetry(order, Duration.ofSeconds(5));
    }

    @Test
    void whileTheBreakerIsNotClosedRedisIsNotCalledAndOneWarnIsLogged() {
        for (RedisCircuitBreaker.State state : List.of(RedisCircuitBreaker.State.OPEN,
                RedisCircuitBreaker.State.HALF_OPEN)) {
            when(breaker.state()).thenReturn(state);
            assertThat(enqueuer.enqueueNow(List.of(UUID.randomUUID(), UUID.randomUUID()), Trigger.OFFER_EXPIRED))
                    .isFalse();
            enqueuer.scheduleRetryAfterCommit(UUID.randomUUID(), Duration.ofSeconds(1));
        }

        verify(queue, never()).enqueueAll(any(), any());
        verify(queue, never()).scheduleRetry(any(), any());
        List<ILoggingEvent> warns = warns();
        assertThat(warns).hasSize(4);
        assertThat(warns.get(0).getFormattedMessage()).contains("jobs=2").contains("reason=breaker_open")
                .contains("consecutive_failures=1").contains("fallback=reconciler");
        assertThat(warns.get(2).getFormattedMessage()).contains("reason=breaker_half_open")
                .contains("consecutive_failures=3");
    }

    @Test
    void aFailedBatchIsOneWarnWithoutStackAndTheFirstSuccessLogsTheRecovery() {
        List<UUID> ids = List.of(UUID.randomUUID(), UUID.randomUUID());
        when(queue.enqueueAll(any(), any()))
                .thenThrow(new RedisUnavailableException("dispatch_enqueue", false, 2, null))
                .thenThrow(new RedisUnavailableException("dispatch_enqueue", false, 2, null))
                .thenReturn(2L);

        assertThat(enqueuer.enqueueNow(ids, Trigger.READY)).isFalse();
        assertThat(enqueuer.enqueueNow(ids, Trigger.READY)).isFalse();
        assertThat(enqueuer.enqueueNow(ids, Trigger.READY)).isTrue();
        assertThat(enqueuer.enqueueNow(ids, Trigger.READY)).isTrue();

        List<ILoggingEvent> warns = warns();
        assertThat(warns).hasSize(2);
        assertThat(warns).allSatisfy(e -> {
            assertThat(e.getLevel()).isEqualTo(Level.WARN);
            assertThat(e.getThrowableProxy()).isNull();
            assertThat(e.getFormattedMessage()).contains("jobs=2").contains("RedisUnavailableException");
        });
        List<ILoggingEvent> recovered = logs.list.stream()
                .filter(e -> e.getFormattedMessage().startsWith("event=dispatch_enqueue_recovered ")).toList();
        assertThat(recovered).hasSize(1);
        assertThat(recovered.getFirst().getFormattedMessage()).contains("after_failures=2");
        assertThat(enqueuer.consecutiveFailures()).isZero();
    }

    @Test
    void anEmptyBatchDoesNothing() {
        enqueuer.enqueueAfterCommit(List.of(), Trigger.OFFER_EXPIRED);

        verify(queue, never()).enqueueAll(any(), any());
        assertThat(warns()).isEmpty();
    }

    private List<ILoggingEvent> warns() {
        return logs.list.stream().filter(e -> e.getFormattedMessage().startsWith("event=dispatch_enqueue_failed "))
                .toList();
    }
}
