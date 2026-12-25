package com.tomato.live.common.ratelimit;

import com.tomato.live.common.error.ApiException;
import com.tomato.live.common.error.ErrorCode;
import jakarta.servlet.http.HttpServletResponse;
import java.util.Map;
import org.springframework.http.HttpHeaders;

/**
 * Result of taking one token. {@code limit} is the bucket size; {@code retryAfterMs} is the time until the next token
 * (0 when allowed). {@link #UNLIMITED} (limit 0) means no limit was applied: limiting is off or Redis is unavailable.
 */
public record RateLimitDecision(boolean allowed, int limit, long remaining, long retryAfterMs) {

    public static final RateLimitDecision UNLIMITED = new RateLimitDecision(true, 0, 0, 0);

    public static final String LIMIT_HEADER = "X-RateLimit-Limit";
    public static final String REMAINING_HEADER = "X-RateLimit-Remaining";

    /** Whole seconds for {@code Retry-After}, rounded up so that a client which waits that long gets a token. */
    public long retryAfterSeconds() {
        return (retryAfterMs + 999) / 1000;
    }

    /** Writes the {@code X-RateLimit-*} headers; when refused also {@code Retry-After}, then throws the 429. */
    public void enforce(HttpServletResponse response) {
        if (limit == 0) {
            return;
        }
        response.setHeader(LIMIT_HEADER, Integer.toString(limit));
        response.setHeader(REMAINING_HEADER, Long.toString(remaining));
        if (!allowed) {
            response.setHeader(HttpHeaders.RETRY_AFTER, Long.toString(retryAfterSeconds()));
            throw new ApiException(ErrorCode.RATE_LIMITED, "Too many requests, slow down",
                    Map.of("limit", limit, "retry_after_s", retryAfterSeconds()));
        }
    }
}
