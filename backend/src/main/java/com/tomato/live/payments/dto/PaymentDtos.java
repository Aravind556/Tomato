package com.tomato.live.payments.dto;

import com.fasterxml.jackson.annotation.JsonProperty;
import io.swagger.v3.oas.annotations.media.Schema;
import java.math.BigDecimal;
import java.util.UUID;

public final class PaymentDtos {

    private PaymentDtos() {
    }

    /** The 200 body of the webhook. */
    public record WebhookAck(boolean received, boolean duplicate) {
    }

    /** A validated webhook body (parsed only after the signature was verified). {@code amount} may be null for unknown types. */
    public record WebhookEvent(String id, String type, UUID orderId, BigDecimal amount) {

        public static final String SUCCEEDED = "payment.succeeded";
        public static final String FAILED = "payment.failed";

        public boolean supported() {
            return SUCCEEDED.equals(type) || FAILED.equals(type);
        }
    }

    /** Documentation-only schema of the request body (the controller reads the raw bytes). */
    @Schema(name = "PaymentWebhookRequest")
    public record WebhookRequestDoc(
            @Schema(description = "Provider event id; a repeat of an applied id is acknowledged as a "
                    + "duplicate, a rejected amount does not consume the id", example = "evt_1001") String id,
            @Schema(description = "payment.succeeded (marks the order PAID) or payment.failed; other types are "
                    + "acknowledged and ignored", example = "payment.succeeded") String type,
            Data data) {

        @Schema(name = "PaymentWebhookData")
        public record Data(
                @JsonProperty("order_id") @Schema(description = "Order id") UUID orderId,
                @Schema(description = "Decimal rupees; must equal the order total (2 dp)", example = "245.00")
                BigDecimal amount) {
        }
    }
}
