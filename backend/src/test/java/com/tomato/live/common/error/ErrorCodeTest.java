package com.tomato.live.common.error;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.Arrays;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.stream.Collectors;
import org.junit.jupiter.api.Test;

class ErrorCodeTest {

    /** CONTEXT.md §3 "ErrorCode → HTTP", verbatim. */
    private static final Map<String, Integer> CONTRACT = new LinkedHashMap<>();

    static {
        CONTRACT.put("VALIDATION_FAILED", 400);
        CONTRACT.put("IDEMPOTENCY_KEY_MISSING", 400);
        CONTRACT.put("MALFORMED_SIGNATURE", 400);
        CONTRACT.put("METHOD_NOT_ALLOWED", 405);
        CONTRACT.put("NOT_ACCEPTABLE", 406);
        CONTRACT.put("UNSUPPORTED_MEDIA_TYPE", 415);
        CONTRACT.put("UNAUTHENTICATED", 401);
        CONTRACT.put("INVALID_SIGNATURE", 401);
        CONTRACT.put("STALE_WEBHOOK", 401);
        CONTRACT.put("FORBIDDEN", 403);
        CONTRACT.put("NOT_FOUND", 404);
        CONTRACT.put("ILLEGAL_TRANSITION", 409);
        CONTRACT.put("PAYMENT_REQUIRED", 409);
        CONTRACT.put("OFFER_EXPIRED", 409);
        CONTRACT.put("OFFER_NOT_PENDING", 409);
        CONTRACT.put("ORDER_NOT_AVAILABLE", 409);
        CONTRACT.put("RIDER_AT_CAPACITY", 409);
        CONTRACT.put("RIDER_OFFLINE", 409);
        CONTRACT.put("IDEMPOTENCY_KEY_REUSED", 422);
        CONTRACT.put("AMOUNT_MISMATCH", 422);
        CONTRACT.put("RATE_LIMITED", 429);
        CONTRACT.put("INTERNAL_ERROR", 500);
        CONTRACT.put("SERVICE_UNAVAILABLE", 503);
    }

    @Test
    void everyCodeMapsToItsContractStatusAndNothingIsInvented() {
        Map<String, Integer> actual = Arrays.stream(ErrorCode.values())
                .collect(Collectors.toMap(Enum::name, c -> c.status().value(), (a, b) -> a, HashMap::new));

        assertThat(actual).isEqualTo(CONTRACT);
    }

    @Test
    void bareFrameworkStatusesMapToVocabularyCodes() {
        assertThat(ErrorCode.forStatus(400)).isEqualTo(ErrorCode.VALIDATION_FAILED);
        assertThat(ErrorCode.forStatus(401)).isEqualTo(ErrorCode.UNAUTHENTICATED);
        assertThat(ErrorCode.forStatus(403)).isEqualTo(ErrorCode.FORBIDDEN);
        assertThat(ErrorCode.forStatus(404)).isEqualTo(ErrorCode.NOT_FOUND);
        assertThat(ErrorCode.forStatus(405)).isEqualTo(ErrorCode.METHOD_NOT_ALLOWED);
        assertThat(ErrorCode.forStatus(406)).isEqualTo(ErrorCode.NOT_ACCEPTABLE);
        assertThat(ErrorCode.forStatus(415)).isEqualTo(ErrorCode.UNSUPPORTED_MEDIA_TYPE);
        assertThat(ErrorCode.forStatus(413)).isEqualTo(ErrorCode.VALIDATION_FAILED);
        assertThat(ErrorCode.forStatus(429)).isEqualTo(ErrorCode.RATE_LIMITED);
        assertThat(ErrorCode.forStatus(500)).isEqualTo(ErrorCode.INTERNAL_ERROR);
        assertThat(ErrorCode.forStatus(502)).isEqualTo(ErrorCode.INTERNAL_ERROR);
        assertThat(ErrorCode.forStatus(503)).isEqualTo(ErrorCode.SERVICE_UNAVAILABLE);
    }

    @Test
    void apiExceptionCarriesCodeMessageAndImmutableDetails() {
        Map<String, Object> details = new HashMap<>();
        details.put("from", "READY");
        ApiException ex = new ApiException(ErrorCode.ILLEGAL_TRANSITION, "Cannot move READY -> ACCEPTED", details);
        details.put("later", "ignored");

        assertThat(ex.code()).isEqualTo(ErrorCode.ILLEGAL_TRANSITION);
        assertThat(ex.getMessage()).isEqualTo("Cannot move READY -> ACCEPTED");
        assertThat(ex.details()).containsExactly(Map.entry("from", "READY"));
        assertThatThrownBy(() -> ex.details().put("x", 1)).isInstanceOf(UnsupportedOperationException.class);
        assertThat(new ApiException(ErrorCode.NOT_FOUND, "x", null).details()).isEmpty();
    }

    @Test
    void envelopeHasCodeNameAndNeverNullDetails() {
        ApiErrorResponse body = ApiErrorResponse.of(ErrorCode.FORBIDDEN, "no", null, "rid-1");

        assertThat(body.error().code()).isEqualTo("FORBIDDEN");
        assertThat(body.error().details()).isEmpty();
        assertThat(body.error().requestId()).isEqualTo("rid-1");
    }

    @Test
    void fieldNamesAreReportedInSnakeCase() {
        assertThat(GlobalExceptionHandler.toSnakeCase("riderCapacity")).isEqualTo("rider_capacity");
        assertThat(GlobalExceptionHandler.toSnakeCase("near.lat")).isEqualTo("near.lat");
        assertThat(GlobalExceptionHandler.toSnakeCase("dropoff.addressLine")).isEqualTo("dropoff.address_line");
    }
}
