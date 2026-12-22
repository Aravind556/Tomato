package com.tomato.live.payments.controller;

import com.tomato.live.common.db.DbRetry;
import com.tomato.live.common.error.ApiException;
import com.tomato.live.common.error.ErrorCode;
import com.tomato.live.payments.dto.PaymentDtos.WebhookAck;
import com.tomato.live.payments.dto.PaymentDtos.WebhookEvent;
import com.tomato.live.payments.dto.PaymentDtos.WebhookRequestDoc;
import com.tomato.live.payments.service.PaymentService;
import com.tomato.live.payments.service.SignatureVerifier;
import com.tomato.live.payments.service.WebhookParser;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.media.Content;
import io.swagger.v3.oas.annotations.media.Schema;
import io.swagger.v3.oas.annotations.security.SecurityRequirements;
import io.swagger.v3.oas.annotations.tags.Tag;
import java.util.LinkedHashMap;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * Grader-frozen payment webhook (CLAUDE.md §1). Public (no JWT); authenticity comes from the HMAC over the
 * RAW body bytes, which is why the body is bound as {@code byte[]} and never re-serialised. The body size is
 * capped before buffering by {@link WebhookBodyLimitFilter} ({@code app.webhook.max-body-bytes}).
 * <p>
 * A {@code payment.succeeded} whose amount differs from the order total is recorded (one {@code PAYMENT_REJECTED}
 * order event) and answered 422. A rejected amount does not consume the event id: resending the same id with the
 * correct amount pays the order. An applied event id is idempotent: repeats return duplicate:true and change
 * nothing (D15).
 */
@RestController
@RequestMapping("/api/payments")
@Tag(name = "Payments")
public class PaymentWebhookController {

    public static final String SIGNATURE_HEADER = "X-Signature";

    private static final Logger log = LoggerFactory.getLogger(PaymentWebhookController.class);

    private final SignatureVerifier verifier;
    private final WebhookParser parser;
    private final PaymentService paymentService;
    private final DbRetry dbRetry;

    public PaymentWebhookController(SignatureVerifier verifier, WebhookParser parser, PaymentService paymentService,
                                    DbRetry dbRetry) {
        this.verifier = verifier;
        this.parser = parser;
        this.paymentService = paymentService;
        this.dbRetry = dbRetry;
    }

    @PostMapping("/webhook")
    @SecurityRequirements
    @Operation(summary = "Payment provider webhook (signed, no JWT)",
            description = "Header `X-Signature: t=<unix seconds>,v1=<hex HMAC-SHA256(secret, \"<t>.<raw body>\")>`. "
                    + "Checked in this order: body size (400 VALIDATION_FAILED, `details.max_body_bytes`) → header shape (400 MALFORMED_SIGNATURE) → signature over the raw "
                    + "bytes (401 INVALID_SIGNATURE) → timestamp within 300 s (401 STALE_WEBHOOK) → JSON "
                    + "(400 VALIDATION_FAILED). `payment.succeeded` marks the order PAID when `data.amount` equals "
                    + "the order total (else 422 AMOUNT_MISMATCH, order stays unpaid); unknown order → 404. "
                    + "`payment.failed` marks a PENDING order FAILED. Other event types are acknowledged and "
                    + "ignored. A rejected amount does not consume the event id: resending the same id with the "
                    + "correct amount pays the order. An applied event id is idempotent: repeats return "
                    + "`duplicate:true` (200) and change nothing, whatever their amount. "
                    + "Bodies larger than `app.webhook.max-body-bytes` (default 65536) → 400 VALIDATION_FAILED "
                    + "with `details.max_body_bytes`. If the database is overloaded the call answers "
                    + "503 SERVICE_UNAVAILABLE with `Retry-After`; retrying is safe.",
            requestBody = @io.swagger.v3.oas.annotations.parameters.RequestBody(required = true,
                    content = @Content(mediaType = "application/json", schema = @Schema(implementation = WebhookRequestDoc.class))))
    public WebhookAck receive(
            // required in the docs; bound as optional so a missing header is our 400 MALFORMED_SIGNATURE
            @Parameter(required = true, description = "t=<unix seconds>,v1=<hex HMAC-SHA256(secret, \"<t>.<raw body>\")>",
                    example = "t=1766400000,v1=5257a869e7ecebeda32affa62cdca3fa51cad7e77a0e56ff536d0ce8e108d8bd")
            @RequestHeader(name = SIGNATURE_HEADER, required = false) String signature,
            @RequestBody(required = false) byte[] rawBody) {
        long signedAt;
        try {
            signedAt = verifier.verify(signature, rawBody);
        } catch (ApiException e) {
            log.warn("event=payment_webhook_rejected reason={} body_bytes={}", e.code(),
                    rawBody == null ? 0 : rawBody.length);
            throw e;
        }
        WebhookEvent event = parser.parse(rawBody);

        // Retried on DB pool exhaustion around the transaction (D14); safe because the event id dedupes.
        PaymentService.Result result = dbRetry.critical("payment_webhook",
                () -> paymentService.process(event, signedAt));
        if (result.kind() == PaymentService.Kind.REJECTED) {
            Map<String, Object> details = new LinkedHashMap<>();
            details.put("order_id", event.orderId().toString());
            details.put("expected", result.expected().setScale(2).toPlainString());
            details.put("received", result.received().toPlainString());
            throw new ApiException(ErrorCode.AMOUNT_MISMATCH, "Webhook amount does not match the order total",
                    details);
        }
        return new WebhookAck(true, result.kind() == PaymentService.Kind.DUPLICATE);
    }
}
