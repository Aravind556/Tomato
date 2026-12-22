package com.tomato.live.payments.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.tomato.live.common.error.ApiException;
import com.tomato.live.common.error.ErrorCode;
import com.tomato.live.payments.dto.PaymentDtos.WebhookEvent;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.json.JsonMapper;

class WebhookParserTest {

    private static final UUID ORDER = UUID.randomUUID();
    private final WebhookParser parser = new WebhookParser(JsonMapper.builder().build());

    private static byte[] b(String s) {
        return s.getBytes(StandardCharsets.UTF_8);
    }

    private static String body(String type, String amountJson) {
        return "{\"id\":\"evt_1\",\"type\":\"" + type + "\",\"data\":{\"order_id\":\"" + ORDER + "\",\"amount\":"
                + amountJson + "}}";
    }

    private void assertInvalid(String json, String field) {
        assertThatThrownBy(() -> parser.parse(b(json))).isInstanceOfSatisfying(ApiException.class, e -> {
            assertThat(e.code()).isEqualTo(ErrorCode.VALIDATION_FAILED);
            assertThat(e.details().toString()).contains(field);
        });
    }

    @Test
    void parsesTheContractBodyAndIgnoresUnknownFields() {
        WebhookEvent e = parser.parse(b("{\"extra\":[1],\"id\":\"evt_1\",\"type\":\"payment.succeeded\",\"data\":"
                + "{\"x\":true,\"order_id\":\"" + ORDER + "\",\"amount\":245.10}}"));
        assertThat(e.id()).isEqualTo("evt_1");
        assertThat(e.type()).isEqualTo("payment.succeeded");
        assertThat(e.orderId()).isEqualTo(ORDER);
        assertThat(e.amount()).isEqualByComparingTo("245.10");
        assertThat(e.supported()).isTrue();
    }

    @Test
    void amountsAreExactDecimalsWhateverTheirJsonShape() {
        for (String json : new String[] {"245", "245.0", "245.00", "\"245.00\"", "\" 245 \"", "2.45E2"}) {
            assertThat(parser.parse(b(body("payment.succeeded", json))).amount()).as(json).isEqualByComparingTo("245");
        }
        // 17 significant digits survive (a double would not)
        assertThat(parser.parse(b(body("payment.succeeded", "12345678.12"))).amount())
                .isEqualByComparingTo(new BigDecimal("12345678.12"));
        assertThat(parser.parse(b(body("payment.succeeded", "0.1"))).amount()).isEqualByComparingTo("0.1");
    }

    @Test
    void moreThanTwoDecimalsIsAValidBodyThatWillMismatch() {
        assertThat(parser.parse(b(body("payment.succeeded", "245.004"))).amount().toPlainString()).isEqualTo("245.004");
    }

    @Test
    void badAmountsAre400() {
        for (String json : new String[] {"-1", "-0.01", "100000000", "\"abc\"", "\"\"",
                "true", "[1]", "{\"a\":1}", "null"}) {
            assertInvalid(body("payment.succeeded", json), "data.amount");
        }
        // absurd exponents: rejected either by the number reader or by the range check, never a hang
        assertInvalid(body("payment.succeeded", "1e999999999"), "");
        assertInvalid(body("payment.succeeded", "1e-999"), "");
        assertInvalid("{\"id\":\"e\",\"type\":\"payment.succeeded\",\"data\":{\"order_id\":\"" + ORDER + "\"}}",
                "data.amount");
    }

    @Test
    void amountIsOptionalForFailedEvents() {
        WebhookEvent e = parser.parse(b("{\"id\":\"e\",\"type\":\"payment.failed\",\"data\":{\"order_id\":\""
                + ORDER + "\"}}"));
        assertThat(e.amount()).isNull();
        assertThat(e.orderId()).isEqualTo(ORDER);
    }

    @Test
    void unknownTypesNeedOnlyIdAndType() {
        WebhookEvent e = parser.parse(b("{\"id\":\"e\",\"type\":\"payment.refunded\"}"));
        assertThat(e.supported()).isFalse();
        assertThat(e.orderId()).isNull();
    }

    @Test
    void structuralProblemsAre400() {
        assertInvalid("", "body");
        assertInvalid("not json", "body");
        assertInvalid("{\"id\":", "body");
        assertInvalid("[]", "body");
        assertInvalid("\"x\"", "body");
        assertInvalid("null", "body");
        assertInvalid("{\"type\":\"payment.succeeded\"}", "id");
        assertInvalid("{\"id\":5,\"type\":\"payment.succeeded\"}", "id");
        assertInvalid("{\"id\":\" \",\"type\":\"payment.succeeded\"}", "id");
        assertInvalid("{\"id\":\"" + "x".repeat(256) + "\",\"type\":\"payment.succeeded\"}", "id");
        assertInvalid("{\"id\":\"e\"}", "type");
        assertInvalid("{\"id\":\"e\",\"type\":\"payment.succeeded\"}", "data");
        assertInvalid("{\"id\":\"e\",\"type\":\"payment.succeeded\",\"data\":[]}", "data");
        assertInvalid("{\"id\":\"e\",\"type\":\"payment.succeeded\",\"data\":{\"amount\":1}}", "data.order_id");
        assertInvalid("{\"id\":\"e\",\"type\":\"payment.succeeded\",\"data\":{\"order_id\":\"nope\",\"amount\":1}}",
                "data.order_id");
    }

    @Test
    void nullBodyIsInvalidJson() {
        assertThatThrownBy(() -> parser.parse(null)).isInstanceOf(ApiException.class);
    }

    @Test
    void onlyCanonical36CharacterUuidsAreAccepted() {
        for (String bad : new String[] {"1-1-1-1-1", "11111111111111111111111111111111",
                "{" + ORDER + "}", " " + ORDER, ORDER + " ", ORDER.toString().substring(1),
                "0-0-0-0-0000000000000000000000"}) {
            assertInvalid("{\"id\":\"e\",\"type\":\"payment.succeeded\",\"data\":{\"order_id\":\"" + bad
                    + "\",\"amount\":1}}", "data.order_id");
        }
        assertThat(parser.parse(b(body("payment.succeeded", "1"))).orderId()).isEqualTo(ORDER);
        assertThat(parser.parse(b(body("payment.succeeded", "1").replace(ORDER.toString(),
                ORDER.toString().toUpperCase()))).orderId()).isEqualTo(ORDER);
    }
}
