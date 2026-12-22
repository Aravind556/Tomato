package com.tomato.live.payments.service;

import com.tomato.live.common.error.ApiException;
import com.tomato.live.common.error.ErrorCode;
import com.tomato.live.events.entity.OrderEventType;
import com.tomato.live.events.service.OrderEventLog;
import com.tomato.live.orders.entity.PaymentStatus;
import com.tomato.live.orders.repository.OrderRepository;
import com.tomato.live.orders.repository.OrderRepository.PaymentView;
import com.tomato.live.payments.dto.PaymentDtos.WebhookEvent;
import com.tomato.live.payments.entity.PaymentEvent;
import com.tomato.live.payments.entity.PaymentOutcome;
import com.tomato.live.payments.repository.PaymentEventRepository;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Applies a signature-verified webhook event in ONE transaction:
 * <ol>
 *   <li>lock the order row (404 if unknown, nothing written);</li>
 *   <li>if the event id was already APPLIED (a {@code payment_events} row exists), it is a duplicate:
 *       200 {@code duplicate:true}, one {@code PAYMENT_DUPLICATE_IGNORED}, nothing else, whatever the amount;</li>
 *   <li>a {@code payment.succeeded} whose amount differs from the order total is REJECTED: one
 *       {@code PAYMENT_REJECTED} row, and the event id is NOT claimed;</li>
 *   <li>otherwise claim the event id ({@code INSERT … ON CONFLICT DO NOTHING}; 0 rows = another order's delivery
 *       of the same id claimed it first → duplicate), then the conditional UPDATE of {@code payment_status}
 *       (row count checked) and the {@code order_events} row.</li>
 * </ol>
 * Because the order lock serialises deliveries per order, the claim lookup and the decision cannot go stale: N
 * parallel deliveries of one event id give exactly one transition and N-1 duplicates, and N different ids for one
 * order give exactly one PAID.
 * <p>
 * An event id is consumed only when it is applied (D15). A rejected amount does not consume it: the HMAC binds the
 * amount to the body, so a correctly signed later delivery of the same id with the correct amount is a genuine
 * payment and pays the order. Every rejected delivery gets its own 422 and its own {@code PAYMENT_REJECTED} row.
 * <p>
 * A rejected amount is NOT thrown from here: throwing would roll back the audit row. The result tells the
 * controller to answer 422 after this transaction committed.
 */
@Service
public class PaymentService {

    private static final Logger log = LoggerFactory.getLogger(PaymentService.class);

    public enum Kind { PROCESSED, DUPLICATE, REJECTED }

    /** {@code expected} / {@code received} are set for {@link Kind#REJECTED} only. */
    public record Result(Kind kind, BigDecimal expected, BigDecimal received) {
        static Result of(Kind kind) {
            return new Result(kind, null, null);
        }
    }

    private final OrderRepository orders;
    private final PaymentEventRepository payments;
    private final OrderEventLog eventLog;

    public PaymentService(OrderRepository orders, PaymentEventRepository payments, OrderEventLog eventLog) {
        this.orders = orders;
        this.payments = payments;
        this.eventLog = eventLog;
    }

    @Transactional
    public Result process(WebhookEvent event, long signatureTs) {
        if (!event.supported()) {
            log.info("event=payment_webhook_ignored event_id={} type={} reason=unknown_type", event.id(), event.type());
            return Result.of(Kind.PROCESSED);
        }
        PaymentView order = orders.lockPaymentView(event.orderId()).orElseThrow(() -> new ApiException(
                ErrorCode.NOT_FOUND, "Order not found", Map.of("order_id", event.orderId().toString())));

        // An applied id is a duplicate whatever its amount; checked BEFORE the amount so a replay of an applied
        // id with a different amount is still 200 duplicate:true. Under the order lock this read is current for
        // every delivery to this order (READ COMMITTED: fresh snapshot per statement, taken after the lock).
        Optional<PaymentEvent> applied = payments.findById(event.id());
        if (applied.isPresent()) {
            return duplicate(event, order, applied.get());
        }

        boolean succeeded = WebhookEvent.SUCCEEDED.equals(event.type());
        if (succeeded && event.amount().compareTo(order.getTotal()) != 0) {
            return reject(event, order);
        }

        PaymentStatus current = PaymentStatus.valueOf(order.getPaymentStatus());
        PaymentOutcome outcome;
        if (current == PaymentStatus.PAID) {
            outcome = PaymentOutcome.IGNORED_ALREADY_PAID;
        } else if (succeeded) {
            outcome = PaymentOutcome.PAID;
        } else if (current == PaymentStatus.PENDING) {
            outcome = PaymentOutcome.MARKED_FAILED;
        } else {
            outcome = PaymentOutcome.IGNORED_ALREADY_FAILED;
        }

        BigDecimal stored = event.amount() == null ? null : event.amount().setScale(2, RoundingMode.HALF_UP);
        if (payments.insertIfAbsent(event.id(), event.orderId(), event.type(), stored, signatureTs,
                outcome.name()) == 0) {
            // Only reachable when a delivery of this id for ANOTHER order (not serialised by this order's lock)
            // claimed it first; the INSERT waited for that commit, so the row is visible now.
            return duplicate(event, order, payments.findById(event.id()).orElseThrow(
                    () -> new IllegalStateException("payment_events row vanished: " + event.id())));
        }

        Map<String, Object> payload = payload(event, order);
        switch (outcome) {
            case PAID -> {
                requireOneRow(orders.markPaid(event.orderId()), "markPaid");
                payload.put("amount", OrderEventLog.money(order.getTotal())); // 2-dp string (CONTEXT §8)
                payload.put("previous_payment_status", current.name());
                eventLog.append(event.orderId(), OrderEventType.PAYMENT_SUCCEEDED, payload, null);
            }
            case MARKED_FAILED -> {
                requireOneRow(orders.markPaymentFailed(event.orderId()), "markPaymentFailed");
                payload.put("reason", "PAYMENT_FAILED");
                eventLog.append(event.orderId(), OrderEventType.PAYMENT_REJECTED, payload, null);
            }
            case IGNORED_ALREADY_PAID, IGNORED_ALREADY_FAILED -> {
                payload.put("reason", outcome.name());
                eventLog.append(event.orderId(), OrderEventType.PAYMENT_DUPLICATE_IGNORED, payload, null);
            }
        }
        log.info("event=payment_webhook_processed event_id={} order_id={} type={} outcome={} order_status={}",
                event.id(), event.orderId(), event.type(), outcome, order.getStatus());
        return Result.of(Kind.PROCESSED);
    }

    /** Wrong amount: one {@code PAYMENT_REJECTED} row, no state change, and the event id stays unclaimed. */
    private Result reject(WebhookEvent event, PaymentView order) {
        Map<String, Object> payload = payload(event, order);
        payload.put("reason", "AMOUNT_MISMATCH");
        payload.put("expected", OrderEventLog.money(order.getTotal()));
        payload.put("received", event.amount().toPlainString());
        eventLog.append(event.orderId(), OrderEventType.PAYMENT_REJECTED, payload, null);
        log.info("event=payment_webhook_amount_mismatch event_id={} order_id={} expected={} received={} "
                        + "order_status={}", event.id(), event.orderId(), OrderEventLog.money(order.getTotal()),
                event.amount().toPlainString(), order.getStatus());
        return new Result(Kind.REJECTED, order.getTotal(), event.amount());
    }

    /** A delivery of an already applied event id: no state change, one {@code PAYMENT_DUPLICATE_IGNORED} row. */
    private Result duplicate(WebhookEvent event, PaymentView order, PaymentEvent first) {
        Map<String, Object> payload = payload(event, order);
        payload.put("reason", "DUPLICATE_EVENT_ID");
        payload.put("first_outcome", first.getOutcome());
        eventLog.append(event.orderId(), OrderEventType.PAYMENT_DUPLICATE_IGNORED, payload, null);
        log.info("event=payment_webhook_duplicate event_id={} order_id={} first_outcome={}",
                event.id(), event.orderId(), first.getOutcome());
        return Result.of(Kind.DUPLICATE);
    }

    private static Map<String, Object> payload(WebhookEvent event, PaymentView order) {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("event_id", event.id());
        payload.put("event_type", event.type());
        if (event.amount() != null) {
            payload.put("amount", event.amount().toPlainString());
        }
        payload.put("order_status", order.getStatus());
        return payload;
    }

    private static void requireOneRow(int rows, String what) {
        if (rows != 1) { // impossible under the order lock; roll back loudly rather than half-apply
            throw new IllegalStateException(what + " affected " + rows + " rows");
        }
    }
}
