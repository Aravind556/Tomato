package com.tomato.live.common.redis;

import com.tomato.live.common.error.ApiErrorResponse;
import com.tomato.live.common.error.RequestIdFilter;
import jakarta.servlet.http.HttpServletRequest;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;

/**
 * Renders {@link RedisUnavailableException} as the standard error envelope with 503
 * {@code SERVICE_UNAVAILABLE} plus the exception's jittered {@code Retry-After} (D18). Ordered before
 * {@code GlobalExceptionHandler}, which would render the same envelope without that header. Never logs per
 * shed request (a Redis outage would flood the log); the breaker logs its state changes.
 */
@RestControllerAdvice
@Order(Ordered.HIGHEST_PRECEDENCE)
public class RedisUnavailableAdvice {

    private static final Logger log = LoggerFactory.getLogger(RedisUnavailableAdvice.class);

    @ExceptionHandler(RedisUnavailableException.class)
    ResponseEntity<ApiErrorResponse> handle(RedisUnavailableException ex, HttpServletRequest request) {
        if (!ex.shed()) {
            log.debug("event=redis_unavailable op={} path={} cause={}", ex.operation(), request.getRequestURI(),
                    ex.getCause() == null ? null : ex.getCause().getClass().getSimpleName());
        }
        HttpHeaders headers = new HttpHeaders();
        headers.set(HttpHeaders.RETRY_AFTER, Integer.toString(ex.retryAfterSeconds()));
        // concrete Content-Type: skips Accept negotiation (same rule as GlobalExceptionHandler)
        headers.setContentType(MediaType.APPLICATION_JSON);
        return ResponseEntity.status(ex.code().status()).headers(headers)
                .body(ApiErrorResponse.of(ex.code(), ex.getMessage(), ex.details(), RequestIdFilter.current(request)));
    }
}
