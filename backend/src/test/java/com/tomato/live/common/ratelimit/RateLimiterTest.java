package com.tomato.live.common.ratelimit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.tomato.live.common.config.AppProperties;
import com.tomato.live.common.error.ApiException;
import com.tomato.live.common.error.ErrorCode;
import com.tomato.live.common.redis.RedisCircuitBreaker;
import java.util.Random;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.RedisConnectionFailureException;
import org.springframework.data.redis.RedisSystemException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.RedisScript;
import org.springframework.mock.web.MockHttpServletResponse;

class RateLimiterTest {

    private final StringRedisTemplate redis = mock(StringRedisTemplate.class);

    private RateLimiter limiter(boolean enabled) {
        AppProperties properties = mock(AppProperties.class);
        when(properties.rateLimit()).thenReturn(new AppProperties.RateLimit(enabled, 10, 300, 2, 20, 10));
        return new RateLimiter(redis, new RedisCircuitBreaker(AppProperties.RedisBreaker.DEFAULTS, System::nanoTime,
                new Random(1)), properties);
    }

    @Test
    void ordersAreStillAcceptedWhileRedisIsDown() {
        when(redis.execute(any(RedisScript.class), anyList(), any(Object[].class)))
                .thenThrow(new RedisConnectionFailureException("down"));
        RateLimiter limiter = limiter(true);
        for (int i = 0; i < 10; i++) { // also after the breaker opened
            assertThat(limiter.takeOrder(UUID.randomUUID())).isEqualTo(RateLimitDecision.UNLIMITED);
        }
    }

    /** Redis is up but refuses writes, e.g. maxmemory reached: not an outage for the breaker, still no reason to fail. */
    @Test
    void ordersAreStillAcceptedWhenRedisAnswersWithAnError() {
        when(redis.execute(any(RedisScript.class), anyList(), any(Object[].class)))
                .thenThrow(new RedisSystemException("Error in execution",
                        new IllegalStateException("OOM command not allowed when used memory > 'maxmemory'")));
        assertThat(limiter(true).takeOrder(UUID.randomUUID())).isEqualTo(RateLimitDecision.UNLIMITED);
    }

    @Test
    void disabledMeansNoRedisCall() {
        assertThat(limiter(false).takeOrder(UUID.randomUUID())).isEqualTo(RateLimitDecision.UNLIMITED);
        verifyNoInteractions(redis);
    }

    @Test
    void aRefusalSetsTheHeadersAndRoundsRetryAfterUp() {
        MockHttpServletResponse response = new MockHttpServletResponse();
        assertThatThrownBy(() -> new RateLimitDecision(false, 20, 0, 1_001).enforce(response))
                .isInstanceOfSatisfying(ApiException.class, e -> {
                    assertThat(e.code()).isEqualTo(ErrorCode.RATE_LIMITED);
                    assertThat(e.details()).containsEntry("limit", 20).containsEntry("retry_after_s", 2L);
                });
        assertThat(response.getHeader("Retry-After")).isEqualTo("2");
        assertThat(response.getHeader("X-RateLimit-Limit")).isEqualTo("20");
        assertThat(response.getHeader("X-RateLimit-Remaining")).isEqualTo("0");
    }

    @Test
    void noHeadersWhenNoLimitWasApplied() {
        MockHttpServletResponse response = new MockHttpServletResponse();
        RateLimitDecision.UNLIMITED.enforce(response);
        assertThat(response.getHeaderNames()).isEmpty();
    }
}
