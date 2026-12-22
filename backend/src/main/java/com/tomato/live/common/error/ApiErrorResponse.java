package com.tomato.live.common.error;

import java.util.Map;

/** The single error envelope: {"error":{"code","message","details","request_id"}}. */
public record ApiErrorResponse(Body error) {

    public record Body(String code, String message, Map<String, Object> details, String requestId) {
    }

    public static ApiErrorResponse of(ErrorCode code, String message, Map<String, Object> details, String requestId) {
        return new ApiErrorResponse(new Body(code.name(), message, details == null ? Map.of() : details, requestId));
    }
}
