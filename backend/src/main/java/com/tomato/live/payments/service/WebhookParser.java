package com.tomato.live.payments.service;

import com.tomato.live.common.error.ApiException;
import com.tomato.live.common.error.ErrorCode;
import com.tomato.live.payments.dto.PaymentDtos.WebhookEvent;
import java.math.BigDecimal;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.stereotype.Component;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Parses the webhook JSON from the raw bytes, only after the signature was verified. Lenient: unknown
 * fields are ignored. Strict where it matters: {@code id} and {@code type} must be strings; for the two
 * known types {@code data.order_id} must be a UUID and (for succeeded) {@code data.amount} a number or numeric string,
 * 0 to 99999999.99 (a value with more than 2 decimals is a valid body that simply never equals a total: 422, not 400). Floats are read as BigDecimal, so {@code 245.10} never passes through a double.
 * Any problem → 400 {@code VALIDATION_FAILED} with {@code details.fields}.
 */
@Component
public class WebhookParser {

    static final BigDecimal MAX_AMOUNT = new BigDecimal("99999999.99");
    private static final int MAX_SCALE = 12;
    private static final int MAX_ID_LENGTH = 255;
    private static final int CANONICAL_UUID_LENGTH = 36;

    private final JsonMapper jsonMapper;

    public WebhookParser(JsonMapper jsonMapper) {
        this.jsonMapper = jsonMapper;
    }

    public WebhookEvent parse(byte[] rawBody) {
        JsonNode root;
        try {
            root = jsonMapper.reader().with(DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS)
                    .readTree(rawBody == null ? new byte[0] : rawBody);
        } catch (JacksonException e) {
            throw invalid("body", "Body is not valid JSON");
        }
        if (root == null || !root.isObject()) {
            throw invalid("body", "Body must be a JSON object");
        }
        String id = text(root.get("id"), "id");
        if (id.length() > MAX_ID_LENGTH) {
            throw invalid("id", "id is too long");
        }
        String type = text(root.get("type"), "type");
        if (!WebhookEvent.SUCCEEDED.equals(type) && !WebhookEvent.FAILED.equals(type)) {
            return new WebhookEvent(id, type, null, null);
        }
        JsonNode data = root.get("data");
        if (data == null || !data.isObject()) {
            throw invalid("data", "data must be an object");
        }
        UUID orderId;
        try {
            String raw = text(data.get("order_id"), "data.order_id");
            if (raw.length() != CANONICAL_UUID_LENGTH) { // UUID.fromString also accepts "1-1-1-1-1"
                throw new IllegalArgumentException("not canonical");
            }
            orderId = UUID.fromString(raw);
        } catch (IllegalArgumentException e) {
            throw invalid("data.order_id", "order_id must be a UUID");
        }
        boolean amountRequired = WebhookEvent.SUCCEEDED.equals(type);
        JsonNode amountNode = data.get("amount");
        BigDecimal amount = null;
        if (amountNode != null && !amountNode.isNull()) {
            amount = amount(amountNode);
        } else if (amountRequired) {
            throw invalid("data.amount", "amount is required");
        }
        return new WebhookEvent(id, type, orderId, amount);
    }

    private static BigDecimal amount(JsonNode node) {
        BigDecimal value;
        try {
            if (node.isNumber()) {
                value = node.decimalValue();
            } else if (node.isString()) {
                value = new BigDecimal(node.asString().trim());
            } else {
                throw invalid("data.amount", "amount must be a number");
            }
        } catch (NumberFormatException e) {
            throw invalid("data.amount", "amount must be a number");
        }
        if (value.scale() > MAX_SCALE || value.signum() < 0 || value.compareTo(MAX_AMOUNT) > 0) {
            throw invalid("data.amount", "amount must be between 0 and 99999999.99 (at most 12 decimals)");
        }
        return value;
    }

    private static String text(JsonNode node, String field) {
        if (node == null || !node.isString() || node.asString().isBlank()) {
            throw invalid(field, field + " must be a non-blank string");
        }
        return node.asString();
    }

    private static ApiException invalid(String field, String message) {
        return new ApiException(ErrorCode.VALIDATION_FAILED, "Invalid webhook body",
                Map.of("fields", List.of(Map.of("field", field, "message", message))));
    }
}
