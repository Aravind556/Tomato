package com.tomato.live.common.error;

import org.springframework.http.HttpStatus;

/** Every error code the API can return, with its HTTP status (CONTEXT.md §3, frozen vocabulary). */
public enum ErrorCode {
    VALIDATION_FAILED(HttpStatus.BAD_REQUEST),
    IDEMPOTENCY_KEY_MISSING(HttpStatus.BAD_REQUEST),
    MALFORMED_SIGNATURE(HttpStatus.BAD_REQUEST),

    METHOD_NOT_ALLOWED(HttpStatus.METHOD_NOT_ALLOWED),
    NOT_ACCEPTABLE(HttpStatus.NOT_ACCEPTABLE),
    UNSUPPORTED_MEDIA_TYPE(HttpStatus.UNSUPPORTED_MEDIA_TYPE),

    UNAUTHENTICATED(HttpStatus.UNAUTHORIZED),
    INVALID_SIGNATURE(HttpStatus.UNAUTHORIZED),
    STALE_WEBHOOK(HttpStatus.UNAUTHORIZED),

    FORBIDDEN(HttpStatus.FORBIDDEN),

    NOT_FOUND(HttpStatus.NOT_FOUND),

    ILLEGAL_TRANSITION(HttpStatus.CONFLICT),
    PAYMENT_REQUIRED(HttpStatus.CONFLICT),
    OFFER_EXPIRED(HttpStatus.CONFLICT),
    OFFER_NOT_PENDING(HttpStatus.CONFLICT),
    ORDER_NOT_AVAILABLE(HttpStatus.CONFLICT),
    RIDER_AT_CAPACITY(HttpStatus.CONFLICT),
    RIDER_OFFLINE(HttpStatus.CONFLICT),

    IDEMPOTENCY_KEY_REUSED(HttpStatus.UNPROCESSABLE_CONTENT),
    AMOUNT_MISMATCH(HttpStatus.UNPROCESSABLE_CONTENT),

    RATE_LIMITED(HttpStatus.TOO_MANY_REQUESTS),

    INTERNAL_ERROR(HttpStatus.INTERNAL_SERVER_ERROR),

    /** Transient overload (DB pool exhausted); retryable, sent with {@code Retry-After}. */
    SERVICE_UNAVAILABLE(HttpStatus.SERVICE_UNAVAILABLE);

    private final HttpStatus status;

    ErrorCode(HttpStatus status) {
        this.status = status;
    }

    public HttpStatus status() {
        return status;
    }

    /**
     * Code used when the framework (not our code) rejects a request with a bare HTTP status.
     * Other 4xx statuses without a dedicated code (e.g. 413) are reported as {@link #VALIDATION_FAILED}
     * while keeping their real HTTP status.
     */
    public static ErrorCode forStatus(int httpStatus) {
        return switch (httpStatus) {
            case 401 -> UNAUTHENTICATED;
            case 403 -> FORBIDDEN;
            case 404 -> NOT_FOUND;
            case 405 -> METHOD_NOT_ALLOWED;
            case 406 -> NOT_ACCEPTABLE;
            case 415 -> UNSUPPORTED_MEDIA_TYPE;
            case 429 -> RATE_LIMITED;
            case 503 -> SERVICE_UNAVAILABLE;
            default -> httpStatus >= 500 ? INTERNAL_ERROR : VALIDATION_FAILED;
        };
    }
}
