package com.tomato.live.riders.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.tomato.live.common.error.ApiException;
import com.tomato.live.common.error.ErrorCode;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.JsonNodeFactory;

/** {@code ts} of a ping: epoch seconds / millis by magnitude, ISO-8601, missing → null, garbage → 400. */
class PingTimestampTest {

    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final long MS = 1_766_400_000_123L; // 2025-12-22T10:40:00.123Z

    private static Long parse(String jsonValue) {
        JsonNode node = JSON.readTree("{\"ts\":" + jsonValue + "}").get("ts");
        return PingTimestamp.toEpochMillis(node);
    }

    @Test
    void missingNullOrBlankMeansServerTime() {
        assertThat(PingTimestamp.toEpochMillis(null)).isNull();
        assertThat(PingTimestamp.toEpochMillis(JSON.readTree("{}").path("ts"))).isNull(); // missing node
        assertThat(parse("null")).isNull();
        assertThat(parse("\"\"")).isNull();
        assertThat(parse("\"   \"")).isNull();
    }

    @Test
    void epochSecondsAreDetectedByMagnitude() {
        assertThat(parse("1766400000")).isEqualTo(1_766_400_000_000L);
        assertThat(parse("\"1766400000\"")).isEqualTo(1_766_400_000_000L);
        assertThat(parse("1766400000.123")).as("fractional seconds keep millis").isEqualTo(MS);
        assertThat(parse("1766400000.1235")).as("half-up to the millisecond").isEqualTo(MS + 1);
        assertThat(parse("99999999999")).as("just below 1e11 is still seconds").isEqualTo(99_999_999_999_000L);
        assertThat(parse("1")).as("a tiny value is seconds, accepted (only orders pings)").isEqualTo(1000L);
        assertThat(parse("0")).isEqualTo(0L);
    }

    @Test
    void epochMillisMicrosAndNanosAreDetectedByMagnitude() {
        assertThat(parse(Long.toString(MS))).isEqualTo(MS);
        assertThat(parse("\"" + MS + "\"")).isEqualTo(MS);
        assertThat(parse("100000000000")).as("1e11 is millis").isEqualTo(100_000_000_000L);
        assertThat(parse(MS + "456")).as("micros").isEqualTo(MS);
        assertThat(parse(MS + "456789")).as("nanos").isEqualTo(MS);
        assertThat(parse("1.766400000123E12")).as("exponent notation").isEqualTo(MS);
    }

    @Test
    void isoStringsWithZoneOffsetOrNoneAreAccepted() {
        assertThat(parse("\"2025-12-22T10:40:00.123Z\"")).isEqualTo(MS);
        assertThat(parse("\"2025-12-22T16:10:00.123+05:30\"")).isEqualTo(MS);
        assertThat(parse("\"2025-12-22T10:40:00.123\"")).as("local date-time read as UTC").isEqualTo(MS);
        assertThat(parse("\"2025-12-22T10:40:00Z\"")).isEqualTo(Instant.parse("2025-12-22T10:40:00Z").toEpochMilli());
    }

    @Test
    void garbageIsAValidationErrorOnTheTsField() {
        for (String bad : List.of("\"yesterday\"", "\"12:00\"", "\"2025-13-40T00:00:00Z\"", "true", "{}", "[1]",
                "-1", "\"-5\"", "1e40", "\"1e999\"", "\"0x10\"", "\"1766400000abc\"")) {
            assertThatThrownBy(() -> parse(bad))
                    .as(bad)
                    .isInstanceOfSatisfying(ApiException.class, e -> {
                        assertThat(e.code()).isEqualTo(ErrorCode.VALIDATION_FAILED);
                        @SuppressWarnings("unchecked")
                        List<Map<String, Object>> fields = (List<Map<String, Object>>) e.details().get("fields");
                        assertThat(fields).singleElement().satisfies(f -> assertThat(f.get("field")).isEqualTo("ts"));
                    });
        }
    }

    /**
     * An unquoted {@code 1e999} overflows a double: the parser yields DoubleNode(±Infinity), whose
     * {@code decimalValue()} throws NumberFormatException (a 500 before the fix). NaN reaches us only from a
     * lenient parser, but is refused the same way.
     */
    @Test
    void nonFiniteNumbersAreAValidationErrorOnTheTsFieldNotA500() {
        assertThat(JSON.readTree("{\"ts\":1e999}").get("ts").doubleValue()).as("precondition: overflow")
                .isInfinite();
        List<JsonNode> nodes = List.of(
                JSON.readTree("{\"ts\":1e999}").get("ts"),
                JSON.readTree("{\"ts\":-1e999}").get("ts"),
                JsonNodeFactory.instance.numberNode(Double.POSITIVE_INFINITY),
                JsonNodeFactory.instance.numberNode(Double.NEGATIVE_INFINITY),
                JsonNodeFactory.instance.numberNode(Double.NaN),
                JsonNodeFactory.instance.numberNode(Float.NaN),
                JsonNodeFactory.instance.numberNode(Float.POSITIVE_INFINITY));
        for (JsonNode node : nodes) {
            assertThatThrownBy(() -> PingTimestamp.toEpochMillis(node))
                    .as(node.toString())
                    .isInstanceOfSatisfying(ApiException.class, e -> {
                        assertThat(e.code()).isEqualTo(ErrorCode.VALIDATION_FAILED);
                        @SuppressWarnings("unchecked")
                        List<Map<String, Object>> fields = (List<Map<String, Object>>) e.details().get("fields");
                        assertThat(fields).singleElement().satisfies(f -> {
                            assertThat(f.get("field")).isEqualTo("ts");
                            assertThat(f.get("message")).isEqualTo("ts must be a finite number");
                        });
                    });
        }
        // a large but finite double is still parsed normally
        assertThat(PingTimestamp.toEpochMillis(JsonNodeFactory.instance.numberNode(1.7664E12))).isEqualTo(1_766_400_000_000L);
    }
}
