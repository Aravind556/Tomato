package com.tomato.live.payments.controller;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.tomato.live.common.db.TestDbRetry;
import com.tomato.live.common.error.ApiException;
import com.tomato.live.common.error.ErrorCode;
import com.tomato.live.payments.dto.PaymentDtos.WebhookAck;
import com.tomato.live.payments.service.PaymentService;
import com.tomato.live.payments.service.PaymentService.Kind;
import com.tomato.live.payments.service.PaymentService.Result;
import com.tomato.live.payments.service.SignatureVerifier;
import com.tomato.live.payments.service.WebhookParser;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.sql.SQLTransientConnectionException;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.transaction.CannotCreateTransactionException;
import tools.jackson.databind.json.JsonMapper;

/**
 * CONTEXT.md D14 at the webhook controller: {@code PaymentService.process} runs inside
 * {@code DbRetry.critical("payment_webhook", ...)}; a pool-acquisition timeout is retried, other failures are
 * not, and a bad signature never reaches the service. Plain unit test (real controller, real parser, real
 * DbRetry with 1-2 ms backoff, mocked verifier and service).
 */
class PaymentWebhookControllerRetryTest {

    private static final int MAX_ATTEMPTS = 3;

    private final SignatureVerifier verifier = mock(SignatureVerifier.class);
    private final PaymentService service = mock(PaymentService.class);
    private final PaymentWebhookController controller = new PaymentWebhookController(verifier,
            new WebhookParser(JsonMapper.builder().build()), service, TestDbRetry.fast(MAX_ATTEMPTS));

    private final UUID orderId = UUID.randomUUID();
    private final byte[] body = ("{\"id\":\"evt_1\",\"type\":\"payment.succeeded\",\"data\":{\"order_id\":\"" + orderId
            + "\",\"amount\":245.00}}").getBytes(StandardCharsets.UTF_8);

    private static RuntimeException poolTimeout() {
        return new CannotCreateTransactionException("Could not open JPA EntityManager for transaction",
                new SQLTransientConnectionException("HikariPool-1 - Connection is not available, request timed out"));
    }

    @Test
    void poolTimeoutsAreRetriedAndTheCallerSeesTheSingleSuccess() {
        when(verifier.verify(any(), any())).thenReturn(1L);
        when(service.process(any(), anyLong())).thenThrow(poolTimeout()).thenThrow(poolTimeout())
                .thenReturn(new Result(Kind.PROCESSED, null, null));

        WebhookAck ack = controller.receive("t=1,v1=x", body);

        assertThat(ack).isEqualTo(new WebhookAck(true, false));
        verify(service, times(3)).process(any(), anyLong());
    }

    @Test
    void givesUpAfterMaxAttemptsAndRethrowsThePoolTimeout() {
        when(verifier.verify(any(), any())).thenReturn(1L);
        RuntimeException timeout = poolTimeout();
        when(service.process(any(), anyLong())).thenThrow(timeout);

        assertThatThrownBy(() -> controller.receive("t=1,v1=x", body)).isSameAs(timeout);

        verify(service, times(MAX_ATTEMPTS)).process(any(), anyLong());
    }

    @Test
    void otherFailuresAreNeverRetried() {
        when(verifier.verify(any(), any())).thenReturn(1L);
        ApiException notFound = new ApiException(ErrorCode.NOT_FOUND, "Order not found", null);
        when(service.process(any(), anyLong())).thenThrow(notFound);

        assertThatThrownBy(() -> controller.receive("t=1,v1=x", body)).isSameAs(notFound);

        verify(service, times(1)).process(any(), anyLong());
    }

    @Test
    void aRejectedSignatureNeverReachesTheService() {
        ApiException forged = new ApiException(ErrorCode.INVALID_SIGNATURE, "Invalid signature", null);
        when(verifier.verify(any(), any())).thenThrow(forged);

        assertThatThrownBy(() -> controller.receive("t=1,v1=x", body)).isSameAs(forged);

        verify(service, never()).process(any(), anyLong());
    }

    @Test
    void anAmountMismatchResultBecomes422WithExpectedAndReceivedAfterTheTransaction() {
        when(verifier.verify(any(), any())).thenReturn(1L);
        when(service.process(any(), anyLong()))
                .thenReturn(new Result(Kind.REJECTED, new BigDecimal("245.5"), new BigDecimal("1.00")));

        assertThatThrownBy(() -> controller.receive("t=1,v1=x", body)).isInstanceOfSatisfying(ApiException.class, e -> {
            assertThat(e.code()).isEqualTo(ErrorCode.AMOUNT_MISMATCH);
            assertThat(e.details().toString()).contains("245.50").contains("1.00").contains(orderId.toString());
        });
    }
}
