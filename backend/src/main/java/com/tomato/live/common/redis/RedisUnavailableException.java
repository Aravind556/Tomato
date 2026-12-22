package com.tomato.live.common.redis;

import com.tomato.live.common.error.ApiException;
import com.tomato.live.common.error.ErrorCode;
import java.util.Map;

/**
 * Redis could not serve a call: either the circuit breaker shed it without touching Redis ({@code shed = true})
 * or Redis failed / timed out. Rendered as 503 {@code SERVICE_UNAVAILABLE} with a random
 * {@code Retry-After} of {@link #retryAfterSeconds()} seconds by {@link RedisUnavailableAdvice} (CONTEXT.md D18).
 * It is an {@link ApiException}, so even without that advice the client still gets the 503 envelope.
 */
public class RedisUnavailableException extends ApiException {

    private final String operation;
    private final boolean shed;
    private final int retryAfterSeconds;

    public RedisUnavailableException(String operation, boolean shed, int retryAfterSeconds, Throwable cause) {
        super(ErrorCode.SERVICE_UNAVAILABLE, "Service temporarily unavailable, retry shortly",
                Map.of("retry_after_s", retryAfterSeconds));
        this.operation = operation;
        this.shed = shed;
        this.retryAfterSeconds = retryAfterSeconds;
        if (cause != null) {
            initCause(cause);
        }
    }

    public String operation() {
        return operation;
    }

    /** True when the breaker rejected the call without sending anything to Redis. */
    public boolean shed() {
        return shed;
    }

    public int retryAfterSeconds() {
        return retryAfterSeconds;
    }
}
