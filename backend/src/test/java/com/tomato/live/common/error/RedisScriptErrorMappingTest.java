package com.tomato.live.common.error;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchRuntimeException;

import com.tomato.live.common.config.AppProperties;
import com.tomato.live.common.redis.RedisCircuitBreaker;
import com.tomato.live.common.redis.RedisUnavailableException;
import io.lettuce.core.RedisCommandExecutionException;
import java.time.Duration;
import java.util.random.RandomGenerator;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.RedisSystemException;
import org.springframework.http.HttpHeaders;
import org.springframework.http.ResponseEntity;
import org.springframework.mock.web.MockHttpServletRequest;

/**
 * D18 failure classification, end to end through the error handler: a Lua runtime error that reaches a request
 * through the Redis circuit breaker is a 500 {@code INTERNAL_ERROR} for that request (logged by
 * {@code handleUnexpected}), never the 503 + Retry-After of an outage, and it does not open the breaker.
 * {@link RedisSystemException} is neither an {@link ApiException} nor an MVC framework exception, so Spring routes
 * it to the {@code @ExceptionHandler(Exception.class)} method called here.
 */
class RedisScriptErrorMappingTest {

    private final RedisCircuitBreaker breaker = new RedisCircuitBreaker(
            new AppProperties.RedisBreaker(1, Duration.ofSeconds(5), Duration.ofSeconds(1), Duration.ofSeconds(5)),
            System::nanoTime, RandomGenerator.getDefault());
    private final GlobalExceptionHandler handler = new GlobalExceptionHandler();

    @Test
    void aLuaRuntimeErrorIsA500InternalErrorAndLeavesTheBreakerClosed() {
        RuntimeException thrown = catchRuntimeException(() -> breaker.call("ping", () -> {
            throw new RedisSystemException("Error in execution", new RedisCommandExecutionException(
                    "ERR user_script:40: attempt to compare nil with number script: abc, on @user_script:40."));
        }));
        assertThat(thrown).isInstanceOf(RedisSystemException.class).isNotInstanceOf(ApiException.class);
        assertThat(breaker.state()).as("threshold 1, still closed").isEqualTo(RedisCircuitBreaker.State.CLOSED);

        MockHttpServletRequest request = new MockHttpServletRequest("POST", "/api/riders/x/location");
        request.setAttribute(RequestIdFilter.ATTRIBUTE, "rid-lua");
        ResponseEntity<Object> res = handler.handleUnexpected(thrown, request);

        assertThat(res.getStatusCode().value()).isEqualTo(500);
        assertThat(res.getHeaders().containsHeader(HttpHeaders.RETRY_AFTER)).isFalse();
        ApiErrorResponse.Body body = ((ApiErrorResponse) res.getBody()).error();
        assertThat(body.code()).isEqualTo("INTERNAL_ERROR");
        assertThat(body.requestId()).isEqualTo("rid-lua");
        assertThat(body.message()).doesNotContain("user_script", "nil", "Redis");
    }

    @Test
    void aCommandTimeoutIsStillA503WithRetryAfter() {
        RuntimeException thrown = catchRuntimeException(() -> breaker.call("ping", () -> {
            throw new org.springframework.dao.QueryTimeoutException("Redis command timed out");
        }));
        assertThat(thrown).isInstanceOfSatisfying(RedisUnavailableException.class, ex -> {
            assertThat(ex.code()).isEqualTo(ErrorCode.SERVICE_UNAVAILABLE);
            assertThat(ex.shed()).isFalse();
        });
        assertThat(breaker.state()).isEqualTo(RedisCircuitBreaker.State.OPEN);
    }
}
