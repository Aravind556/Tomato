package com.tomato.live.tracking.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;

import com.tomato.live.common.config.AppProperties;
import com.tomato.live.common.config.RedisKeys;
import com.tomato.live.common.redis.RedisCircuitBreaker;
import com.tomato.live.common.redis.RedisCircuitBreaker.State;
import com.tomato.live.common.redis.RedisUnavailableException;
import com.tomato.live.orders.entity.OrderStatus;
import com.tomato.live.orders.service.OrderStatusChanged;
import com.tomato.live.tracking.dto.TrackingDtos.TrackingMessage;
import java.time.Duration;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicLong;
import java.util.random.RandomGenerator;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.data.redis.RedisConnectionFailureException;
import org.springframework.data.redis.core.StringRedisTemplate;
import tools.jackson.databind.PropertyNamingStrategies;
import tools.jackson.databind.json.JsonMapper;

/**
 * D21: status / assigned messages are best-effort. The change is already committed, so publishing must never throw
 * into the caller, and must not touch Redis unless the breaker is CLOSED. Real breaker on a fake clock.
 */
class TrackingPublisherTest {

    private static final int FAILURES_TO_OPEN = 2;
    private static final Duration OPEN_FOR = Duration.ofSeconds(5);

    private final AtomicLong nanos = new AtomicLong(1_000_000_000L);
    private final RedisCircuitBreaker breaker = new RedisCircuitBreaker(
            new AppProperties.RedisBreaker(FAILURES_TO_OPEN, OPEN_FOR, Duration.ofSeconds(1), Duration.ofSeconds(5)),
            nanos::get, RandomGenerator.of("L64X128MixRandom"));
    private final StringRedisTemplate redis = mock(StringRedisTemplate.class);
    private final JsonMapper json = JsonMapper.builder()
            .propertyNamingStrategy(PropertyNamingStrategies.SNAKE_CASE).build();
    private final TrackingPublisher publisher = new TrackingPublisher(redis, breaker, json);

    private final UUID order = UUID.randomUUID();
    private final UUID rider = UUID.randomUUID();

    private TrackingMessage published() {
        ArgumentCaptor<Object> body = ArgumentCaptor.forClass(Object.class);
        verify(redis).convertAndSend(eq(RedisKeys.orderChannel(order)), body.capture());
        return json.readValue((String) body.getValue(), TrackingMessage.class);
    }

    @Test
    void aStatusChangeGoesToTheOrdersChannel() {
        publisher.onStatusChanged(new OrderStatusChanged(order, OrderStatus.READY, OrderStatus.PICKED_UP));

        assertThat(published()).isEqualTo(TrackingMessage.status(order, OrderStatus.READY, OrderStatus.PICKED_UP));
    }

    @Test
    void anAssignmentGoesToTheOrdersChannel() {
        publisher.riderAssigned(order, rider);

        assertThat(published()).isEqualTo(TrackingMessage.assigned(order, rider));
    }

    @Test
    void aFailingRedisNeverThrowsAndCountsTowardsTheBreaker() {
        when(redis.convertAndSend(anyString(), any())).thenThrow(new RedisConnectionFailureException("down"));

        for (int i = 0; i < FAILURES_TO_OPEN; i++) {
            assertThatCode(() -> publisher.riderAssigned(order, rider)).doesNotThrowAnyException();
        }

        assertThat(breaker.state()).isEqualTo(State.OPEN);
    }

    @Test
    void anUnexpectedErrorFromRedisNeverThrowsEither() {
        when(redis.convertAndSend(anyString(), any())).thenThrow(new IllegalStateException("template closed"));

        assertThatCode(() -> publisher.onStatusChanged(
                new OrderStatusChanged(order, OrderStatus.PICKED_UP, OrderStatus.DELIVERED))).doesNotThrowAnyException();
    }

    @Test
    void whileTheBreakerIsOpenRedisIsNotTouched() {
        openBreaker();

        assertThatCode(() -> publisher.riderAssigned(order, rider)).doesNotThrowAnyException();

        verifyNoInteractions(redis);
        assertThat(breaker.snapshot().shed()).as("skipped before the breaker, not shed by it").isZero();
    }

    /** After the cool-down the next call through the breaker is the probe: a best-effort publish must not be it. */
    @Test
    void aPublishIsNeverTheHalfOpenProbe() {
        openBreaker();
        nanos.addAndGet(OPEN_FOR.plusSeconds(1).toNanos());

        publisher.riderAssigned(order, rider);

        verifyNoInteractions(redis);
        assertThat(breaker.snapshot().probes()).isZero();
    }

    @Test
    void whileAnotherCallIsTheHalfOpenProbeNothingIsPublishedAndItResumesOnceClosed() {
        openBreaker();
        nanos.addAndGet(OPEN_FOR.plusSeconds(1).toNanos());
        breaker.run("probe", () -> {
            assertThat(breaker.state()).isEqualTo(State.HALF_OPEN);
            publisher.riderAssigned(order, rider);
            verifyNoInteractions(redis);
        });
        assertThat(breaker.state()).isEqualTo(State.CLOSED);

        publisher.riderAssigned(order, rider);

        assertThat(published()).isEqualTo(TrackingMessage.assigned(order, rider));
        verifyNoMoreInteractions(redis);
    }

    private void openBreaker() {
        for (int i = 0; i < FAILURES_TO_OPEN; i++) {
            try {
                breaker.run("test", () -> {
                    throw new RedisConnectionFailureException("down");
                });
            } catch (RedisUnavailableException expected) {
                // counted
            }
        }
        assertThat(breaker.state()).isEqualTo(State.OPEN);
    }
}
