package com.tomato.live.riders.service;

import com.tomato.live.common.error.ApiException;
import com.tomato.live.common.error.ErrorCode;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.format.DateTimeParseException;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;
import tools.jackson.databind.JsonNode;

/**
 * Lenient parsing of a ping's optional {@code ts} into epoch milliseconds. {@code ts} only orders a rider's
 * pings; liveness always uses the Redis clock.
 * <ul>
 *   <li>missing, JSON null or a blank string → {@code null} (the server time is used)</li>
 *   <li>a number or numeric string, unit detected by magnitude: below 1e11 = seconds (fractions kept to the
 *       millisecond), below 1e14 = milliseconds, below 1e17 = microseconds, else nanoseconds</li>
 *   <li>an ISO-8601 string: instant ({@code 2026-12-22T10:00:00Z}), with an offset ({@code +05:30}), or a local
 *       date-time read as UTC</li>
 *   <li>anything else (negative, non-finite such as an overflowing {@code 1e999}, boolean, object, unparseable
 *       text) → 400 {@code VALIDATION_FAILED} on field {@code ts}</li>
 * </ul>
 * Values far in the future are not rejected here; {@code ping.lua} replaces them with the server time.
 */
public final class PingTimestamp {

    static final BigDecimal SECONDS_BELOW = new BigDecimal("1e11");
    static final BigDecimal MILLIS_BELOW = new BigDecimal("1e14");
    static final BigDecimal MICROS_BELOW = new BigDecimal("1e17");
    private static final BigDecimal THOUSAND = BigDecimal.valueOf(1000);
    private static final BigDecimal MILLION = BigDecimal.valueOf(1_000_000);
    private static final int MAX_INTEGER_DIGITS = 21;
    private static final Pattern NUMERIC = Pattern.compile("[+]?\\d{1,40}(\\.\\d{1,40})?([eE][+-]?\\d{1,3})?");

    private PingTimestamp() {
    }

    /** Epoch millis, or null when absent. */
    public static Long toEpochMillis(JsonNode ts) {
        if (ts == null || ts.isNull() || ts.isMissingNode()) {
            return null;
        }
        if (ts.isNumber()) {
            // A binary floating-point node can hold a non-finite value (an unquoted 1e999 overflows to Infinity,
            // and a lenient parser may accept NaN); decimalValue() would throw on it, so refuse it first.
            if (!ts.isBigDecimal() && !ts.isIntegralNumber() && !Double.isFinite(ts.doubleValue())) {
                throw invalid("ts must be a finite number");
            }
            return fromNumber(ts.decimalValue());
        }
        if (ts.isString()) {
            String text = ts.asString().trim();
            if (text.isEmpty()) {
                return null;
            }
            if (NUMERIC.matcher(text).matches()) {
                return fromNumber(new BigDecimal(text));
            }
            return fromIso(text);
        }
        throw invalid("ts must be epoch seconds, epoch milliseconds or an ISO-8601 date-time");
    }

    private static long fromNumber(BigDecimal value) {
        if (value.signum() < 0) {
            throw invalid("ts must not be negative");
        }
        // integer digits, computed without materialising the number (a value like 1e999999999 stays cheap)
        if (value.signum() > 0 && (long) value.precision() - value.scale() > MAX_INTEGER_DIGITS) {
            throw invalid("ts is out of range");
        }
        BigDecimal millis;
        if (value.compareTo(SECONDS_BELOW) < 0) {
            millis = value.multiply(THOUSAND);
        } else if (value.compareTo(MILLIS_BELOW) < 0) {
            millis = value;
        } else if (value.compareTo(MICROS_BELOW) < 0) {
            millis = value.divide(THOUSAND);
        } else {
            millis = value.divide(MILLION);
        }
        try {
            return millis.setScale(0, RoundingMode.HALF_UP).longValueExact();
        } catch (ArithmeticException e) {
            throw invalid("ts is out of range");
        }
    }

    private static long fromIso(String text) {
        try {
            return Instant.parse(text).toEpochMilli(); // also accepts an offset (JDK 12+)
        } catch (DateTimeParseException ignored) {
            // try the next form
        }
        try {
            return OffsetDateTime.parse(text).toInstant().toEpochMilli();
        } catch (DateTimeParseException ignored) {
            // try the next form
        }
        try {
            return LocalDateTime.parse(text).toInstant(ZoneOffset.UTC).toEpochMilli();
        } catch (DateTimeParseException e) {
            throw invalid("ts must be epoch seconds, epoch milliseconds or an ISO-8601 date-time");
        }
    }

    private static ApiException invalid(String message) {
        return new ApiException(ErrorCode.VALIDATION_FAILED, "Request validation failed",
                Map.of("fields", List.of(Map.of("field", "ts", "message", message))));
    }
}
