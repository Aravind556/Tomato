package com.tomato.live.payments;

import static org.assertj.core.api.Assertions.assertThat;

import com.tomato.live.orders.OrdersITBase;
import com.tomato.live.payments.entity.PaymentOutcome;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import com.tomato.live.common.config.AppProperties;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.http.HttpMethod;
import tools.jackson.databind.JsonNode;

/** The payment webhook through the real HTTP API: signature, window, dedupe, amount, state, races. */
@ExtendWith(OutputCaptureExtension.class)
class PaymentWebhookIT extends OrdersITBase {

    private static final String PATH = "/api/payments/webhook";

    @Autowired
    private AppProperties appProperties;

    // ------------------------------------------------------------------ helpers

    private static String hmac(String secret, long t, byte[] body) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
            mac.update((t + ".").getBytes(StandardCharsets.UTF_8));
            mac.update(body);
            return HexFormat.of().formatHex(mac.doFinal());
        } catch (Exception e) {
            throw new AssertionError(e);
        }
    }

    private static long now() {
        return Instant.now().getEpochSecond();
    }

    private static String header(long t, String body) {
        return "t=" + t + ",v1=" + hmac(WEBHOOK_SECRET, t, body.getBytes(StandardCharsets.UTF_8));
    }

    private static String eventBody(String eventId, UUID orderId, String amount) {
        return "{\"id\":\"" + eventId + "\",\"type\":\"payment.succeeded\",\"data\":{\"order_id\":\"" + orderId
                + "\",\"amount\":" + amount + "}}";
    }

    private ApiResponse sendRaw(String body, String signatureHeader) {
        return request(HttpMethod.POST, PATH, null, body,
                signatureHeader == null ? Map.of() : Map.of("X-Signature", signatureHeader));
    }

    /** A correctly signed delivery of exactly these bytes. */
    private ApiResponse deliver(String body) {
        return sendRaw(body, header(now(), body));
    }

    private ApiResponse deliver(String eventId, UUID orderId, BigDecimal amount) {
        return deliver(eventBody(eventId, orderId, amount.toPlainString()));
    }

    private static String newEventId() {
        return "evt_" + UUID.randomUUID();
    }

    private BigDecimal total(UUID orderId) {
        return jdbc.sql("SELECT total FROM orders WHERE id = :id").param("id", orderId).query(BigDecimal.class).single();
    }

    private String paymentStatus(UUID orderId) {
        return jdbc.sql("SELECT payment_status FROM orders WHERE id = :id").param("id", orderId)
                .query(String.class).single();
    }

    private int paymentEventRows(UUID orderId) {
        return jdbc.sql("SELECT count(*) FROM payment_events WHERE order_id = :id").param("id", orderId)
                .query(Integer.class).single();
    }

    private String outcomeOf(String eventId) {
        return jdbc.sql("SELECT outcome FROM payment_events WHERE event_id = :id").param("id", eventId)
                .query(String.class).single();
    }

    private int eventIdRows(String eventId) {
        return jdbc.sql("SELECT count(*) FROM payment_events WHERE event_id = :id").param("id", eventId)
                .query(Integer.class).single();
    }

    private int timelineSize(UUID orderId) {
        return jdbc.sql("SELECT count(*) FROM order_events WHERE order_id = :id").param("id", orderId)
                .query(Integer.class).single();
    }

    private java.time.Instant updatedAt(UUID orderId) {
        return jdbc.sql("SELECT updated_at FROM orders WHERE id = :id").param("id", orderId)
                .query(java.sql.Timestamp.class).single().toInstant();
    }

    private JsonNode payloadOf(UUID orderId, String type) {
        String json = jdbc.sql("SELECT payload::text FROM order_events WHERE order_id = :id AND type = :t "
                + "ORDER BY seq DESC LIMIT 1").param("id", orderId).param("t", type).query(String.class).single();
        return jsonMapper.readTree(json);
    }

    private static void assertAck(ApiResponse res, boolean duplicate) {
        assertThat(res.status()).as(res.raw()).isEqualTo(200);
        assertThat(names(res.body())).containsExactlyInAnyOrder("received", "duplicate");
        assertThat(res.body().get("received").asBoolean()).isTrue();
        assertThat(res.body().get("duplicate").asBoolean()).isEqualTo(duplicate);
    }

    private void assertUntouched(UUID orderId, int timeline) {
        assertThat(paymentStatus(orderId)).isEqualTo("PENDING");
        assertThat(paymentEventRows(orderId)).isZero();
        assertThat(timelineSize(orderId)).isEqualTo(timeline);
    }

    // ------------------------------------------------------------------ signature

    @Test
    void forgedSignatureIs401AndNothingChanges() {
        Actors a = actors();
        UUID order = placeOrder(a);
        int timeline = timelineSize(order);
        String body = eventBody(newEventId(), order, total(order).toPlainString());
        long t = now();

        ApiResponse res = sendRaw(body, "t=" + t + ",v1=" + hmac("whsec_not_the_secret", t,
                body.getBytes(StandardCharsets.UTF_8)));

        assertErrorEnvelope(res, 401, "INVALID_SIGNATURE");
        assertUntouched(order, timeline);
        // all-zero and truncated-looking signatures of the right shape are forgeries too
        assertErrorEnvelope(sendRaw(body, "t=" + t + ",v1=" + "0".repeat(64)), 401, "INVALID_SIGNATURE");
        assertUntouched(order, timeline);
    }

    @Test
    void staleTimestampIs401EvenWhenGenuinelySignedAndNothingChanges() {
        Actors a = actors();
        UUID order = placeOrder(a);
        int timeline = timelineSize(order);
        String body = eventBody(newEventId(), order, total(order).toPlainString());

        assertErrorEnvelope(sendRaw(body, header(now() - 400, body)), 401, "STALE_WEBHOOK");
        assertErrorEnvelope(sendRaw(body, header(now() + 400, body)), 401, "STALE_WEBHOOK");
        assertUntouched(order, timeline);
        // a replay is rejected even if it was valid when first sent; a fresh signature of the same body works
        assertAck(sendRaw(body, header(now(), body)), false);
    }

    @Test
    void signatureIsCheckedBeforeTheTimestamp() {
        Actors a = actors();
        UUID order = placeOrder(a);
        String body = eventBody(newEventId(), order, total(order).toPlainString());
        long old = now() - 4000;
        String forgedAndStale = "t=" + old + ",v1=" + hmac("whsec_not_the_secret", old,
                body.getBytes(StandardCharsets.UTF_8));

        ApiResponse res = sendRaw(body, forgedAndStale);

        assertErrorEnvelope(res, 401, "INVALID_SIGNATURE"); // an unsigned caller learns nothing about the clock
        assertThat(res.raw()).doesNotContain("tolerance");
    }

    @Test
    void malformedHeaderIs400() {
        Actors a = actors();
        UUID order = placeOrder(a);
        int timeline = timelineSize(order);
        String body = eventBody(newEventId(), order, total(order).toPlainString());
        long t = now();
        String good = header(t, body);

        assertErrorEnvelope(sendRaw(body, null), 400, "MALFORMED_SIGNATURE");
        assertErrorEnvelope(sendRaw(body, ""), 400, "MALFORMED_SIGNATURE");
        assertErrorEnvelope(sendRaw(body, "t=" + t), 400, "MALFORMED_SIGNATURE");
        assertErrorEnvelope(sendRaw(body, good.substring(good.indexOf(",") + 1)), 400, "MALFORMED_SIGNATURE"); // no t
        assertErrorEnvelope(sendRaw(body, "t=" + t + ",v1=xyz"), 400, "MALFORMED_SIGNATURE");
        assertErrorEnvelope(sendRaw(body, "t=abc,v1=" + "a".repeat(64)), 400, "MALFORMED_SIGNATURE");
        assertErrorEnvelope(sendRaw(body, "sha256=" + "a".repeat(64)), 400, "MALFORMED_SIGNATURE");
        assertUntouched(order, timeline);
    }

    @Test
    void headerWhitespaceAndExtraEntriesAreTolerated() {
        Actors a = actors();
        UUID order = placeOrder(a);
        String body = eventBody(newEventId(), order, total(order).toPlainString());
        long t = now();
        String sig = hmac(WEBHOOK_SECRET, t, body.getBytes(StandardCharsets.UTF_8));

        ApiResponse res = sendRaw(body, "t=" + t + ", v0=ignored, v1=" + "f".repeat(64) + ", v1=" + sig);

        assertAck(res, false);
        assertThat(paymentStatus(order)).isEqualTo("PAID");
    }

    @Test
    void theEndpointIsPublicAndIgnoresAStaleBearerToken() {
        Actors a = actors();
        UUID order = placeOrder(a);
        String body = eventBody(newEventId(), order, total(order).toPlainString());

        ApiResponse res = request(HttpMethod.POST, PATH, "not.a.jwt", body, Map.of("X-Signature", header(now(), body)));

        assertAck(res, false);
    }

    // ------------------------------------------------------------------ raw bytes

    @Test
    void theSignatureCoversTheExactBytesNotTheParsedJson() {
        Actors a = actors();
        UUID order = placeOrder(a);
        String amount = total(order).toPlainString();
        // unusual key order, tabs, newlines, CRLF, unknown fields and a trailing newline: all part of the signed bytes
        String odd = "\n\t{ \"data\" : {\"extra\":[1,2,{\"x\":null}],\r\n \"amount\" :   " + amount
                + " , \"order_id\":\"" + order + "\" },\n  \"type\":\"payment.succeeded\", \"ignored\": true,\n"
                + "  \"id\" : \"" + newEventId() + "\"  }\n\n";

        assertAck(deliver(odd), false);

        assertThat(paymentStatus(order)).isEqualTo("PAID");
    }

    @Test
    void theSameJsonReSerialisedDifferentlyFailsTheSignature() {
        Actors a = actors();
        UUID order = placeOrder(a);
        int timeline = timelineSize(order);
        String id = newEventId();
        String amount = total(order).toPlainString();
        String signed = "{ \"id\": \"" + id + "\", \"type\": \"payment.succeeded\", \"data\": { \"order_id\": \""
                + order + "\", \"amount\": " + amount + " } }";
        String compact = eventBody(id, order, amount); // same JSON value, different bytes
        assertThat(jsonMapper.readTree(signed)).isEqualTo(jsonMapper.readTree(compact));
        String signedHeader = header(now(), signed);

        assertErrorEnvelope(sendRaw(compact, signedHeader), 401, "INVALID_SIGNATURE");
        assertErrorEnvelope(sendRaw(signed + "\n", signedHeader), 401, "INVALID_SIGNATURE");
        assertErrorEnvelope(sendRaw(signed.replace(": ", ":"), signedHeader), 401, "INVALID_SIGNATURE");
        assertUntouched(order, timeline);

        assertAck(sendRaw(signed, signedHeader), false); // the original bytes still verify
    }

    @Test
    void aTamperedAmountWithTheOriginalSignatureIs401() {
        Actors a = actors();
        UUID order = placeOrder(a);
        int timeline = timelineSize(order);
        String id = newEventId();
        String cheap = eventBody(id, order, "1.00");
        String signedHeader = header(now(), cheap);
        String real = eventBody(id, order, total(order).toPlainString());

        assertErrorEnvelope(sendRaw(real, signedHeader), 401, "INVALID_SIGNATURE");
        assertUntouched(order, timeline);
    }

    @Test
    void anyContentTypeIsVerifiedOverTheRawBytes() {
        Actors a = actors();
        UUID order = placeOrder(a);
        String body = eventBody(newEventId(), order, total(order).toPlainString());

        ApiResponse res = request(HttpMethod.POST, PATH, null, body,
                Map.of("X-Signature", header(now(), body), "Content-Type", "text/plain"));

        assertAck(res, false);
    }

    // ------------------------------------------------------------------ happy path, dedupe

    @Test
    void validDeliveryMarksTheOrderPaidWithOnePaymentSucceededEvent() {
        Actors a = actors();
        UUID order = placeOrder(a);
        BigDecimal total = total(order);
        String id = newEventId();
        java.time.Instant before = updatedAt(order);
        long t = now();
        // sent with extra trailing zeros: still equal to the total, and logged as a 2-dp string
        String body = eventBody(id, order, total.toPlainString() + "000");

        ApiResponse res = sendRaw(body, header(t, body));

        assertAck(res, false);
        assertThat(paymentStatus(order)).isEqualTo("PAID");
        assertThat(updatedAt(order)).isAfter(before);
        assertThat(eventCount(order, "PAYMENT_SUCCEEDED")).isEqualTo(1);
        assertThat(eventCount(order, "PAYMENT_DUPLICATE_IGNORED")).isZero();
        assertThat(eventCount(order, "PAYMENT_REJECTED")).isZero();
        assertThat(dbStatus(order)).isEqualTo("PLACED"); // payment does not move the order status
        JsonNode payload = payloadOf(order, "PAYMENT_SUCCEEDED");
        assertThat(payload.get("event_id").asString()).isEqualTo(id);
        assertThat(payload.get("amount").asString()).isEqualTo(total.setScale(2).toPlainString());
        assertThat(payload.get("previous_payment_status").asString()).isEqualTo("PENDING");
        // the dedupe row
        assertThat(outcomeOf(id)).isEqualTo("PAID");
        assertThat(jdbc.sql("SELECT signature_ts FROM payment_events WHERE event_id = :id").param("id", id)
                .query(Long.class).single()).isEqualTo(t);
        // visible through the order API
        String adminToken = adminToken();
        assertThat(get("/api/orders/" + order, adminToken).body().get("payment_status").asString()).isEqualTo("PAID");
        assertThat(get("/api/orders/" + order, a.customerToken()).body().get("timeline").toString())
                .contains("PAYMENT_SUCCEEDED");
    }

    @Test
    void amountsMayBeSentAsNumbersOrStringsWithAnyTrailingZeros() {
        Actors a = actors();
        UUID o1 = placeOrder(a);
        UUID o2 = placeOrder(a);
        UUID o3 = placeOrder(a);

        assertAck(deliver(eventBody(newEventId(), o1, "\"" + total(o1).toPlainString() + "\"")), false);
        assertAck(deliver(eventBody(newEventId(), o2, total(o2).stripTrailingZeros().toPlainString())), false);
        assertAck(deliver(eventBody(newEventId(), o3, total(o3).toPlainString() + "000")), false);

        for (UUID o : List.of(o1, o2, o3)) {
            assertThat(paymentStatus(o)).isEqualTo("PAID");
        }
    }

    @Test
    void duplicateEventIdIs200DuplicateWithOneStateChangeAndOneIgnoredEvent() {
        Actors a = actors();
        UUID order = placeOrder(a);
        String id = newEventId();
        assertAck(deliver(id, order, total(order)), false);
        java.time.Instant afterFirst = updatedAt(order);
        int timelineAfterFirst = timelineSize(order);

        ApiResponse again = deliver(id, order, total(order));

        assertAck(again, true);
        assertThat(paymentStatus(order)).isEqualTo("PAID");
        assertThat(updatedAt(order)).isEqualTo(afterFirst);
        assertThat(eventCount(order, "PAYMENT_SUCCEEDED")).isEqualTo(1);
        assertThat(eventCount(order, "PAYMENT_DUPLICATE_IGNORED")).isEqualTo(1);
        assertThat(timelineSize(order)).isEqualTo(timelineAfterFirst + 1);
        assertThat(paymentEventRows(order)).isEqualTo(1);
        assertThat(payloadOf(order, "PAYMENT_DUPLICATE_IGNORED").get("first_outcome").asString()).isEqualTo("PAID");
        // a third and fourth delivery keep answering the same
        assertAck(deliver(id, order, total(order)), true);
        assertThat(eventCount(order, "PAYMENT_DUPLICATE_IGNORED")).isEqualTo(2);
        assertThat(eventCount(order, "PAYMENT_SUCCEEDED")).isEqualTo(1);
    }

    @Test
    void aSecondPaymentWithANewEventIdForAPaidOrderChangesNothing() {
        Actors a = actors();
        UUID order = placeOrder(a);
        assertAck(deliver(newEventId(), order, total(order)), false);
        java.time.Instant afterFirst = updatedAt(order);
        String second = newEventId();

        assertAck(deliver(second, order, total(order)), false); // a new event id is not a duplicate delivery

        assertThat(paymentStatus(order)).isEqualTo("PAID");
        assertThat(updatedAt(order)).isEqualTo(afterFirst);
        assertThat(eventCount(order, "PAYMENT_SUCCEEDED")).isEqualTo(1);
        assertThat(eventCount(order, "PAYMENT_DUPLICATE_IGNORED")).isEqualTo(1);
        assertThat(payloadOf(order, "PAYMENT_DUPLICATE_IGNORED").get("reason").asString())
                .isEqualTo("IGNORED_ALREADY_PAID");
        assertThat(outcomeOf(second)).isEqualTo("IGNORED_ALREADY_PAID");
    }

    // ------------------------------------------------------------------ amount mismatch

    @Test
    void amountMismatchIs422LeavesTheOrderUnpaidAndRecordsARejection() {
        Actors a = actors();
        UUID order = placeOrder(a);
        BigDecimal total = total(order);
        String id = newEventId();
        java.time.Instant before = updatedAt(order);

        ApiResponse res = deliver(eventBody(id, order, "1.00"));

        assertErrorEnvelope(res, 422, "AMOUNT_MISMATCH");
        assertThat(res.error().get("details").get("expected").asString()).isEqualTo(total.toPlainString());
        assertThat(res.error().get("details").get("received").asString()).isEqualTo("1.00");
        assertThat(res.error().get("details").get("order_id").asString()).isEqualTo(order.toString());
        assertThat(paymentStatus(order)).isEqualTo("PENDING");
        assertThat(updatedAt(order)).isEqualTo(before);
        assertThat(eventCount(order, "PAYMENT_REJECTED")).isEqualTo(1);
        assertThat(eventCount(order, "PAYMENT_SUCCEEDED")).isZero();
        JsonNode payload = payloadOf(order, "PAYMENT_REJECTED");
        assertThat(payload.get("reason").asString()).isEqualTo("AMOUNT_MISMATCH");
        assertThat(payload.get("expected").asString()).isEqualTo(total.toPlainString());
        assertThat(payload.get("received").asString()).isEqualTo("1.00");
        assertThat(payload.get("event_id").asString()).isEqualTo(id);
        // D15: a rejected amount does not consume the event id
        assertThat(eventIdRows(id)).isZero();
        assertThat(paymentEventRows(order)).isZero();
        // the accept gate still blocks
        assertErrorEnvelope(setStatus(order, a.restaurantToken(), "ACCEPTED"), 409, "PAYMENT_REQUIRED");
    }

    @Test
    void closeButWrongAmountsAreAllRejected() {
        Actors a = actors();
        UUID order = placeOrder(a);
        BigDecimal total = total(order);
        for (String amount : new String[] {total.add(new BigDecimal("0.01")).toPlainString(),
                total.subtract(new BigDecimal("0.01")).toPlainString(), total.toPlainString() + "4",
                "0", "0.00", total.multiply(BigDecimal.TEN).toPlainString()}) {
            assertErrorEnvelope(deliver(eventBody(newEventId(), order, amount)), 422, "AMOUNT_MISMATCH");
        }
        assertThat(paymentStatus(order)).isEqualTo("PENDING");
        assertThat(eventCount(order, "PAYMENT_REJECTED")).isEqualTo(6);
    }

    @Test
    void aRejectedAmountDoesNotConsumeTheEventIdAndTheCorrectedDeliveryOfTheSameIdPays() {
        Actors a = actors();
        UUID order = placeOrder(a);
        String id = newEventId();

        assertErrorEnvelope(deliver(eventBody(id, order, "1.00")), 422, "AMOUNT_MISMATCH");
        // the same wrong delivery again: 422 again, its own PAYMENT_REJECTED row, still nothing claimed
        assertErrorEnvelope(deliver(eventBody(id, order, "1.00")), 422, "AMOUNT_MISMATCH");
        assertThat(paymentStatus(order)).isEqualTo("PENDING");
        assertThat(eventCount(order, "PAYMENT_REJECTED")).isEqualTo(2);
        assertThat(eventCount(order, "PAYMENT_DUPLICATE_IGNORED")).isZero();
        assertThat(eventIdRows(id)).isZero();
        assertThat(paymentEventRows(order)).isZero();
        // the accept gate holds after any number of rejections
        assertErrorEnvelope(setStatus(order, a.restaurantToken(), "ACCEPTED"), 409, "PAYMENT_REQUIRED");

        // the corrected delivery of the SAME id is a genuine payment
        assertAck(deliver(id, order, total(order)), false);
        assertThat(paymentStatus(order)).isEqualTo("PAID");
        assertThat(eventCount(order, "PAYMENT_SUCCEEDED")).isEqualTo(1);
        assertThat(eventCount(order, "PAYMENT_REJECTED")).isEqualTo(2);
        assertThat(eventIdRows(id)).isEqualTo(1);
        assertThat(outcomeOf(id)).isEqualTo("PAID");

        // now the id is applied: a repeat is a duplicate and changes nothing
        java.time.Instant afterPaid = updatedAt(order);
        assertAck(deliver(id, order, total(order)), true);
        assertThat(eventCount(order, "PAYMENT_SUCCEEDED")).isEqualTo(1);
        assertThat(eventCount(order, "PAYMENT_DUPLICATE_IGNORED")).isEqualTo(1);
        assertThat(eventIdRows(id)).isEqualTo(1);
        assertThat(updatedAt(order)).isEqualTo(afterPaid);

        ApiResponse accepted = setStatus(order, a.restaurantToken(), "ACCEPTED");
        assertThat(accepted.status()).as(accepted.raw()).isEqualTo(200);
        assertThat(dbStatus(order)).isEqualTo("ACCEPTED");
    }

    @Test
    void aWrongAmountOnAnAlreadyPaidOrderIsStillRejectedAndNeverDowngrades() {
        Actors a = actors();
        UUID order = placeOrder(a);
        assertAck(deliver(newEventId(), order, total(order)), false);

        String wrongId = newEventId();
        assertErrorEnvelope(deliver(eventBody(wrongId, order, "1.00")), 422, "AMOUNT_MISMATCH");

        assertThat(paymentStatus(order)).isEqualTo("PAID");
        assertThat(eventCount(order, "PAYMENT_SUCCEEDED")).isEqualTo(1);
        assertThat(eventCount(order, "PAYMENT_REJECTED")).isEqualTo(1);
        assertThat(eventIdRows(wrongId)).isZero();
    }

    // ------------------------------------------------------------------ order lookup and states

    @Test
    void unknownOrderIs404AndNothingIsRecorded() {
        UUID ghost = UUID.randomUUID();
        String id = newEventId();

        ApiResponse res = deliver(id, ghost, new BigDecimal("100.00"));

        assertErrorEnvelope(res, 404, "NOT_FOUND");
        assertThat(jdbc.sql("SELECT count(*) FROM payment_events WHERE event_id = :id").param("id", id)
                .query(Integer.class).single()).isZero();
        // a 404 does not consume the id either (D15: only an applied id is consumed)
        Actors a = actors();
        UUID real = placeOrder(a);
        assertAck(deliver(id, real, total(real)), false);
        assertThat(paymentStatus(real)).isEqualTo("PAID");
        assertThat(outcomeOf(id)).isEqualTo("PAID");
    }

    @Test
    void paymentForACancelledOrderIsRecordedAsPaidWithoutTouchingTheStatus() {
        Actors a = actors();
        UUID order = placeOrder(a);
        assertThat(setStatus(order, a.customerToken(), "CANCELLED", "changed my mind").status()).isEqualTo(200);

        assertAck(deliver(newEventId(), order, total(order)), false);

        assertThat(dbStatus(order)).isEqualTo("CANCELLED");
        assertThat(paymentStatus(order)).isEqualTo("PAID"); // the money did arrive; support/refunds see it
        assertThat(payloadOf(order, "PAYMENT_SUCCEEDED").get("order_status").asString()).isEqualTo("CANCELLED");
        // the order is still terminal
        assertErrorEnvelope(setStatus(order, a.restaurantToken(), "ACCEPTED"), 409, "ILLEGAL_TRANSITION");
    }

    @Test
    void paymentOnAnOrderThatMovedOnLeavesStatusAlone() {
        Actors a = actors();
        UUID order = placeOrder(a);
        forceStatus(order, "READY");

        assertAck(deliver(newEventId(), order, total(order)), false);

        assertThat(dbStatus(order)).isEqualTo("READY");
        assertThat(paymentStatus(order)).isEqualTo("PAID");
    }

    @Test
    void acceptIsBlockedBeforePaymentAndWorksAfter() {
        Actors a = actors();
        UUID order = placeOrder(a);
        assertErrorEnvelope(setStatus(order, a.restaurantToken(), "ACCEPTED"), 409, "PAYMENT_REQUIRED");
        assertThat(dbStatus(order)).isEqualTo("PLACED");

        assertAck(deliver(newEventId(), order, total(order)), false);

        ApiResponse accepted = setStatus(order, a.restaurantToken(), "ACCEPTED");
        assertThat(accepted.status()).as(accepted.raw()).isEqualTo(200);
        assertThat(accepted.body().get("status").asString()).isEqualTo("ACCEPTED");
        assertThat(accepted.body().get("payment_status").asString()).isEqualTo("PAID");
    }

    @Test
    void paymentFailedMarksAPendingOrderFailedAndALaterSuccessStillPays() {
        Actors a = actors();
        UUID order = placeOrder(a);
        String failId = newEventId();
        String failBody = "{\"id\":\"" + failId + "\",\"type\":\"payment.failed\",\"data\":{\"order_id\":\"" + order
                + "\"}}";

        assertAck(deliver(failBody), false);

        assertThat(paymentStatus(order)).isEqualTo("FAILED");
        assertThat(eventCount(order, "PAYMENT_REJECTED")).isEqualTo(1);
        assertThat(payloadOf(order, "PAYMENT_REJECTED").get("reason").asString()).isEqualTo("PAYMENT_FAILED");
        assertThat(outcomeOf(failId)).isEqualTo("MARKED_FAILED");
        assertErrorEnvelope(setStatus(order, a.restaurantToken(), "ACCEPTED"), 409, "PAYMENT_REQUIRED");

        assertAck(deliver(newEventId(), order, total(order)), false); // customer retried and paid

        assertThat(paymentStatus(order)).isEqualTo("PAID");
        assertThat(eventCount(order, "PAYMENT_SUCCEEDED")).isEqualTo(1);
    }

    @Test
    void paymentFailedNeverDowngradesAPaidOrder() {
        Actors a = actors();
        UUID order = placeOrder(a);
        assertAck(deliver(newEventId(), order, total(order)), false);
        String failBody = "{\"id\":\"" + newEventId() + "\",\"type\":\"payment.failed\",\"data\":{\"order_id\":\""
                + order + "\",\"amount\":" + total(order).toPlainString() + "}}";

        assertAck(deliver(failBody), false);

        assertThat(paymentStatus(order)).isEqualTo("PAID");
        assertThat(eventCount(order, "PAYMENT_DUPLICATE_IGNORED")).isEqualTo(1);
        assertThat(eventCount(order, "PAYMENT_REJECTED")).isZero();
    }

    @Test
    void unknownEventTypesAreAcknowledgedAndIgnoredWithoutAnyWrite() {
        Actors a = actors();
        UUID order = placeOrder(a);
        int timeline = timelineSize(order);
        int rowsBefore = jdbc.sql("SELECT count(*) FROM payment_events").query(Integer.class).single();

        for (String type : new String[] {"payment.refunded", "charge.dispute.created"}) {
            assertAck(deliver("{\"id\":\"" + newEventId() + "\",\"type\":\"" + type + "\",\"data\":{\"order_id\":\""
                    + order + "\",\"amount\":5}}"), false);
        }
        assertAck(deliver("{\"id\":\"" + newEventId() + "\",\"type\":\"ping\"}"), false);

        assertUntouched(order, timeline);
        assertThat(jdbc.sql("SELECT count(*) FROM payment_events").query(Integer.class).single()).isEqualTo(rowsBefore);
    }

    // ------------------------------------------------------------------ validation (after a valid signature)

    @Test
    void validatesTheBodyOnlyAfterTheSignature() {
        Actors a = actors();
        UUID order = placeOrder(a);
        int timeline = timelineSize(order);

        // unsigned garbage: the caller learns only about the signature
        assertErrorEnvelope(sendRaw("not json", "t=" + now() + ",v1=" + "a".repeat(64)), 401, "INVALID_SIGNATURE");

        String[] bad = {
                "not json", "", "[]", "{}", "{\"id\":\"e\"}", "{\"id\":\"e\",\"type\":\"payment.succeeded\"}",
                "{\"id\":\"e\",\"type\":\"payment.succeeded\",\"data\":{\"order_id\":\"nope\",\"amount\":1}}",
                "{\"id\":\"e\",\"type\":\"payment.succeeded\",\"data\":{\"order_id\":\"" + order + "\"}}",
                eventBody(newEventId(), order, "\"abc\""), eventBody(newEventId(), order, "-5"),
                eventBody(newEventId(), order, "null"), "{\"id\":7,\"type\":\"payment.succeeded\"}"
        };
        for (String body : bad) {
            assertErrorEnvelope(deliver(body), 400, "VALIDATION_FAILED");
        }
        assertUntouched(order, timeline);
    }

    @Test
    void paymentFailedTwiceOnAFailedOrderIsIgnoredAndStaysFailed() {
        Actors a = actors();
        UUID order = placeOrder(a);
        String failed = "{\"id\":\"%s\",\"type\":\"payment.failed\",\"data\":{\"order_id\":\"" + order + "\"}}";
        assertAck(deliver(failed.formatted(newEventId())), false);
        String second = newEventId();

        assertAck(deliver(failed.formatted(second)), false);

        assertThat(paymentStatus(order)).isEqualTo("FAILED");
        assertThat(eventCount(order, "PAYMENT_REJECTED")).isEqualTo(1);
        assertThat(eventCount(order, "PAYMENT_DUPLICATE_IGNORED")).isEqualTo(1);
        assertThat(outcomeOf(second)).isEqualTo("IGNORED_ALREADY_FAILED");
    }

    @Test
    void anEventIdAlreadyUsedForAnotherOrderIsADuplicateAndNeverPaysTheSecondOrder() {
        Actors a = actors();
        UUID first = placeOrder(a);
        UUID second = placeOrder(a);
        String id = newEventId();
        assertAck(deliver(id, first, total(first)), false);

        ApiResponse res = deliver(id, second, total(second));

        assertAck(res, true);
        assertThat(paymentStatus(first)).isEqualTo("PAID");
        assertThat(paymentStatus(second)).isEqualTo("PENDING");
        assertThat(eventCount(second, "PAYMENT_SUCCEEDED")).isZero();
        assertThat(paymentEventRows(second)).isZero();
    }

    @Test
    void anAmountWithMoreThanTwoNonZeroDecimalsIsAMismatchNotAnError() {
        Actors a = actors();
        UUID order = placeOrder(a);

        ApiResponse res = deliver(eventBody(newEventId(), order, total(order).toPlainString() + "1"));

        assertErrorEnvelope(res, 422, "AMOUNT_MISMATCH");
        assertThat(paymentStatus(order)).isEqualTo("PENDING");
    }

    // ------------------------------------------------------------------ body size cap

    private static String padded(String eventId, UUID orderId, String amount, int totalBytes) {
        String head = "{\"id\":\"" + eventId + "\",\"type\":\"payment.succeeded\",\"pad\":\"";
        String tail = "\",\"data\":{\"order_id\":\"" + orderId + "\",\"amount\":" + amount + "}}";
        return head + "a".repeat(totalBytes - head.length() - tail.length()) + tail;
    }

    private void assertTooLarge(ApiResponse res) {
        assertErrorEnvelope(res, 400, "VALIDATION_FAILED");
        assertThat(res.error().get("details").get("max_body_bytes").asInt())
                .isEqualTo(appProperties.webhook().maxBodyBytes());
        assertThat(res.error().get("message").asString()).contains(String.valueOf(appProperties.webhook().maxBodyBytes()))
                .doesNotContain("aaaa");
    }

    @Test
    void aBodyLargerThanTheCapIs400BeforeAnythingElseAndWritesNothing(CapturedOutput output) {
        Actors a = actors();
        UUID order = placeOrder(a);
        int timeline = timelineSize(order);
        String body = padded(newEventId(), order, "1", 200 * 1024);
        assertThat(appProperties.webhook().maxBodyBytes()).isLessThan(body.length());

        // validly signed, unsigned, forged and with a stale timestamp: the size check comes first for all
        assertTooLarge(sendRaw(body, header(now(), body)));
        assertTooLarge(sendRaw(body, null));
        assertTooLarge(sendRaw(body, "t=" + now() + ",v1=" + "0".repeat(64)));
        assertTooLarge(sendRaw(body, header(now() - 3600, body)));
        for (String type : new String[] {"text/plain", "application/x-www-form-urlencoded", "application/octet-stream"}) {
            assertTooLarge(request(HttpMethod.POST, PATH, null, body,
                    Map.of("X-Signature", header(now(), body), "Content-Type", type)));
        }

        assertUntouched(order, timeline);
        assertThat(paymentEventRows(order)).isZero();
        assertThat(output.getAll()).contains("event=payment_webhook_body_too_large")
                .doesNotContain("aaaaaaaa");
    }

    @Test
    void aChunkedBodyLargerThanTheCapIs400WithoutAContentLengthAndWritesNothing() throws Exception {
        Actors a = actors();
        UUID order = placeOrder(a);
        int timeline = timelineSize(order);
        String body = padded(newEventId(), order, "1", 200 * 1024);

        java.net.http.HttpResponse<String> res = java.net.http.HttpClient.newBuilder()
                .version(java.net.http.HttpClient.Version.HTTP_1_1).build()
                .send(java.net.http.HttpRequest.newBuilder(java.net.URI.create("http://localhost:" + port + PATH))
                        .header("Content-Type", "application/json").header("X-Signature", header(now(), body))
                        .POST(java.net.http.HttpRequest.BodyPublishers.ofInputStream(
                                () -> new java.io.ByteArrayInputStream(body.getBytes(StandardCharsets.UTF_8))))
                        .build(), java.net.http.HttpResponse.BodyHandlers.ofString());

        assertThat(res.statusCode()).as(res.body()).isEqualTo(400);
        JsonNode error = jsonMapper.readTree(res.body()).get("error");
        assertThat(error.get("code").asString()).isEqualTo("VALIDATION_FAILED");
        assertThat(error.get("details").get("max_body_bytes").asInt()).isEqualTo(appProperties.webhook().maxBodyBytes());
        assertThat(error.get("request_id").asString()).isNotBlank()
                .isEqualTo(res.headers().firstValue("X-Request-Id").orElseThrow());
        assertUntouched(order, timeline);
    }

    @Test
    void aChunkedBodyWithinTheCapStillWorks() throws Exception {
        Actors a = actors();
        UUID order = placeOrder(a);
        String body = eventBody(newEventId(), order, total(order).toPlainString());

        java.net.http.HttpResponse<String> res = java.net.http.HttpClient.newBuilder()
                .version(java.net.http.HttpClient.Version.HTTP_1_1).build()
                .send(java.net.http.HttpRequest.newBuilder(java.net.URI.create("http://localhost:" + port + PATH))
                        .header("Content-Type", "application/json").header("X-Signature", header(now(), body))
                        .POST(java.net.http.HttpRequest.BodyPublishers.ofInputStream(
                                () -> new java.io.ByteArrayInputStream(body.getBytes(StandardCharsets.UTF_8))))
                        .build(), java.net.http.HttpResponse.BodyHandlers.ofString());

        assertThat(res.statusCode()).as(res.body()).isEqualTo(200);
        assertThat(paymentStatus(order)).isEqualTo("PAID");
    }

    @Test
    void aBodyExactlyAtTheCapPassesTheSizeCheckAndFailsAsInvalidJsonOnly() {
        Actors a = actors();
        UUID order = placeOrder(a);
        int timeline = timelineSize(order);
        int cap = appProperties.webhook().maxBodyBytes();
        String garbage = "x".repeat(cap);

        ApiResponse res = deliver(garbage);

        assertErrorEnvelope(res, 400, "VALIDATION_FAILED");
        assertThat(res.error().get("details").has("max_body_bytes")).isFalse();
        assertThat(res.error().get("details").has("fields")).isTrue();
        assertThat(deliver("x".repeat(cap + 1)).error().get("details").has("max_body_bytes")).isTrue();
        assertUntouched(order, timeline);
        // and a real signed event of exactly cap bytes is processed normally
        String exact = padded(newEventId(), order, total(order).toPlainString(), cap);
        assertThat(exact.getBytes(StandardCharsets.UTF_8)).hasSize(cap);
        assertAck(deliver(exact), false);
        assertThat(paymentStatus(order)).isEqualTo("PAID");
    }

    // ------------------------------------------------------------------ re-delivery of an event id (D15)

    @Test
    void aWrongAmountReplayOfAnAppliedIdIsADuplicateNotA422() {
        Actors a = actors();
        UUID order = placeOrder(a);
        String id = newEventId();
        assertAck(deliver(id, order, total(order)), false);
        java.time.Instant afterPaid = updatedAt(order);

        ApiResponse replay = deliver(eventBody(id, order, "1.00"));

        assertAck(replay, true); // the id is consumed: the claim is checked before the amount
        assertThat(paymentStatus(order)).isEqualTo("PAID");
        assertThat(updatedAt(order)).isEqualTo(afterPaid);
        assertThat(eventCount(order, "PAYMENT_REJECTED")).isZero();
        assertThat(eventCount(order, "PAYMENT_SUCCEEDED")).isEqualTo(1);
        assertThat(eventCount(order, "PAYMENT_DUPLICATE_IGNORED")).isEqualTo(1);
        assertThat(payloadOf(order, "PAYMENT_DUPLICATE_IGNORED").get("first_outcome").asString()).isEqualTo("PAID");
        assertThat(eventIdRows(id)).isEqualTo(1);
    }

    @Test
    void aRejectedIdDeliveredForAnotherOrderWithThatOrdersTotalPaysThatOrder() {
        Actors a = actors();
        UUID first = placeOrder(a);
        UUID second = placeOrder(a);
        String id = newEventId();
        assertErrorEnvelope(deliver(eventBody(id, first, "1.00")), 422, "AMOUNT_MISMATCH");

        ApiResponse res = deliver(id, second, total(second));

        assertAck(res, false);
        assertThat(paymentStatus(second)).isEqualTo("PAID");
        assertThat(eventCount(second, "PAYMENT_SUCCEEDED")).isEqualTo(1);
        assertThat(paymentStatus(first)).isEqualTo("PENDING");
        assertThat(eventCount(first, "PAYMENT_REJECTED")).isEqualTo(1);
        assertThat(paymentEventRows(first)).isZero();
        assertThat(jdbc.sql("SELECT order_id FROM payment_events WHERE event_id = :id").param("id", id)
                .query(UUID.class).single()).isEqualTo(second);
        // the id now belongs to the second order: the first order can no longer be paid with it
        assertAck(deliver(id, first, total(first)), true);
        assertThat(paymentStatus(first)).isEqualTo("PENDING");
    }

    @Test
    void everyRejectionReportsItsOwnRequestAmount() {
        Actors a = actors();
        UUID order = placeOrder(a);
        String id = newEventId();
        assertErrorEnvelope(deliver(eventBody(id, order, "1.00")), 422, "AMOUNT_MISMATCH");

        ApiResponse res = deliver(eventBody(id, order, "2.00"));

        assertErrorEnvelope(res, 422, "AMOUNT_MISMATCH");
        JsonNode details = res.error().get("details");
        assertThat(details.get("received").asString()).isEqualTo("2.00");
        assertThat(details.get("expected").asString()).isEqualTo(total(order).toPlainString());
        assertThat(details.has("event_id_already_rejected")).isFalse();
        assertThat(res.error().get("message").asString()).isEqualTo("Webhook amount does not match the order total");
        assertThat(jdbc.sql("SELECT payload->>'received' FROM order_events WHERE order_id = :id "
                + "AND type = 'PAYMENT_REJECTED' ORDER BY seq").param("id", order).query(String.class).list())
                .containsExactly("1.00", "2.00");
    }

    @Test
    void anAppliedIdDeliveredForAnotherOrderWithAWrongAmountIsADuplicateNotA422() {
        // D15 "every repeat (any amount, ANY order)": the applied-id lookup is by event id alone, before the amount
        Actors a = actors();
        UUID first = placeOrder(a);
        UUID second = placeOrder(a);
        String id = newEventId();
        assertAck(deliver(id, first, total(first)), false);
        int secondTimeline = timelineSize(second);

        ApiResponse res = deliver(eventBody(id, second, "1.00"));

        assertAck(res, true);
        assertThat(paymentStatus(second)).isEqualTo("PENDING");
        assertThat(eventCount(second, "PAYMENT_REJECTED")).isZero();
        assertThat(eventCount(second, "PAYMENT_DUPLICATE_IGNORED")).isEqualTo(1);
        assertThat(timelineSize(second)).isEqualTo(secondTimeline + 1);
        assertThat(paymentEventRows(second)).isZero();
        assertThat(paymentStatus(first)).isEqualTo("PAID");
        assertThat(eventCount(first, "PAYMENT_SUCCEEDED")).isEqualTo(1);
    }

    // ------------------------------------------------------------------ order JSON and vocabulary

    /**
     * GET /api/orders/{id} as customer, restaurant and admin: the contract fields stay, {@code payment_status}
     * is current and the timeline types are exactly {@code timelineTypes} (no role filtering of payment events
     * before step 5). Returns the last timeline entry.
     */
    private JsonNode assertOrderJson(UUID order, Actors a, String admin, String paymentStatus,
                                     String... timelineTypes) {
        BigDecimal total = total(order);
        JsonNode last = null;
        for (String token : List.of(a.customerToken(), a.restaurantToken(), admin)) {
            ApiResponse res = get("/api/orders/" + order, token);
            assertThat(res.status()).as(res.raw()).isEqualTo(200);
            JsonNode body = res.body();
            assertThat(body.get("id").asString()).isEqualTo(order.toString());
            assertThat(body.get("status").asString()).isEqualTo("PLACED"); // a payment never moves the status
            assertThat(money(body.get("total"))).isEqualByComparingTo(total);
            assertThat(body.get("payment_status").asString()).as(res.raw()).isEqualTo(paymentStatus);
            assertThat(body.has("paymentStatus")).isFalse();
            List<String> types = new ArrayList<>();
            for (JsonNode e : body.get("timeline")) {
                types.add(e.get("type").asString());
            }
            assertThat(types).as(res.raw()).containsExactly(timelineTypes);
            last = body.get("timeline").get(body.get("timeline").size() - 1);
        }
        return last;
    }

    private static String failedBody(String eventId, UUID orderId) {
        return "{\"id\":\"" + eventId + "\",\"type\":\"payment.failed\",\"data\":{\"order_id\":\"" + orderId + "\"}}";
    }

    @Test
    void theOrderJsonShowsThePaymentStatusAndThePaymentEventsAfterEachOutcome() {
        Actors a = actors();
        String admin = adminToken();
        UUID order = placeOrder(a);
        String total = total(order).toPlainString();
        String id = newEventId();
        assertOrderJson(order, a, admin, "PENDING", "ORDER_PLACED");

        assertErrorEnvelope(deliver(eventBody(id, order, "1.00")), 422, "AMOUNT_MISMATCH");
        JsonNode rejected = assertOrderJson(order, a, admin, "PENDING", "ORDER_PLACED", "PAYMENT_REJECTED")
                .get("payload");
        assertThat(rejected.get("reason").asString()).isEqualTo("AMOUNT_MISMATCH");
        assertThat(rejected.get("expected").asString()).isEqualTo(total);
        assertThat(rejected.get("received").asString()).isEqualTo("1.00");
        assertThat(rejected.get("event_id").asString()).isEqualTo(id);

        assertAck(deliver(eventBody(id, order, total)), false); // D15: the same id, corrected, pays
        JsonNode succeeded = assertOrderJson(order, a, admin, "PAID", "ORDER_PLACED", "PAYMENT_REJECTED",
                "PAYMENT_SUCCEEDED").get("payload");
        assertThat(succeeded.get("event_id").asString()).isEqualTo(id);
        assertThat(succeeded.get("previous_payment_status").asString()).isEqualTo("PENDING");
        assertThat(money(succeeded.get("amount"))).isEqualByComparingTo(total);

        assertAck(deliver(eventBody(id, order, total)), true);
        JsonNode duplicate = assertOrderJson(order, a, admin, "PAID", "ORDER_PLACED", "PAYMENT_REJECTED",
                "PAYMENT_SUCCEEDED", "PAYMENT_DUPLICATE_IGNORED").get("payload");
        assertThat(duplicate.get("reason").asString()).isEqualTo("DUPLICATE_EVENT_ID");
        assertThat(duplicate.get("first_outcome").asString()).isEqualTo("PAID");

        UUID failed = placeOrder(a);
        assertAck(deliver(failedBody(newEventId(), failed)), false);
        JsonNode failedPayload = assertOrderJson(failed, a, admin, "FAILED", "ORDER_PLACED", "PAYMENT_REJECTED")
                .get("payload");
        assertThat(failedPayload.get("reason").asString()).isEqualTo("PAYMENT_FAILED");
    }

    @Test
    void everyPaymentWordWrittenIsInTheContextVocabulary() {
        Actors a = actors();
        UUID paid = placeOrder(a);
        UUID failed = placeOrder(a);
        String id = newEventId();
        List<String> ids = new ArrayList<>(List.of(id));
        // one delivery per outcome
        assertErrorEnvelope(deliver(eventBody(id, paid, "1.00")), 422, "AMOUNT_MISMATCH");
        assertAck(deliver(id, paid, total(paid)), false);
        assertAck(deliver(id, paid, total(paid)), true);
        String again = newEventId();
        ids.add(again);
        assertAck(deliver(again, paid, total(paid)), false);
        for (int i = 0; i < 2; i++) {
            String f = newEventId();
            ids.add(f);
            assertAck(deliver(failedBody(f, failed)), false);
        }
        List<UUID> orders = List.of(paid, failed);

        // scoped to this test's rows: schema/mapping tests insert raw fixture rows with arbitrary words
        assertThat(jdbc.sql("SELECT DISTINCT type FROM order_events WHERE order_id IN (:ids) AND type <> 'ORDER_PLACED'")
                .param("ids", orders).query(String.class).list())
                .containsExactlyInAnyOrder("PAYMENT_SUCCEEDED", "PAYMENT_REJECTED", "PAYMENT_DUPLICATE_IGNORED");
        assertThat(jdbc.sql("SELECT DISTINCT payload->>'reason' FROM order_events WHERE order_id IN (:ids) "
                        + "AND type LIKE 'PAYMENT%' AND payload->>'reason' IS NOT NULL").param("ids", orders)
                .query(String.class).list())
                .containsExactlyInAnyOrder("AMOUNT_MISMATCH", "DUPLICATE_EVENT_ID", "IGNORED_ALREADY_PAID",
                        "PAYMENT_FAILED", "IGNORED_ALREADY_FAILED");
        assertThat(jdbc.sql("SELECT count(*) FROM order_events WHERE order_id IN (:ids) AND type LIKE 'PAYMENT%' "
                        + "AND payload->>'reason' IS NULL AND type <> 'PAYMENT_SUCCEEDED'").param("ids", orders)
                .query(Integer.class).single()).as("every non-success payment event carries a reason").isZero();
        assertThat(jdbc.sql("SELECT DISTINCT outcome FROM payment_events WHERE event_id IN (:ids)")
                .param("ids", ids).query(String.class).list())
                .containsExactlyInAnyOrderElementsOf(Arrays.stream(PaymentOutcome.values()).map(Enum::name).toList());
        assertThat(jdbc.sql("SELECT DISTINCT payment_status FROM orders WHERE id IN (:ids)").param("ids", orders)
                .query(String.class).list()).containsExactlyInAnyOrder("PAID", "FAILED");
    }

    // ------------------------------------------------------------------ deterministic in-flight races

    /** Text of the webhook's order-lock statement ({@code OrderRepository.lockPaymentView}). */
    private static final String ORDER_LOCK_SQL = "payment_status AS \"paymentStatus\"";
    /** Text of the webhook's claim statement ({@code PaymentEventRepository.insertIfAbsent}). */
    private static final String CLAIM_SQL = "INSERT INTO payment_events (";

    private static void exec(Connection c, String sql, Object... params) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement(sql)) {
            for (int i = 0; i < params.length; i++) {
                ps.setObject(i + 1, params[i]);
            }
            ps.execute();
        }
    }

    private static void insertAppliedRow(Connection c, String eventId, UUID orderId, BigDecimal amount)
            throws SQLException {
        exec(c, "INSERT INTO payment_events (event_id, order_id, type, amount, signature_ts, outcome) "
                + "VALUES (?, ?, 'payment.succeeded', ?, ?, 'PAID')", eventId, orderId, amount, now());
    }

    @Test
    void theWebhookWaitsOnTheOrderLockAndLooksUpTheAppliedIdOnlyAfterIt() throws Exception {
        // Pins two D15 facts deterministically: (1) the order row lock is the FIRST thing the webhook waits on
        // (drop the lock and the request finishes instead of blocking); (2) the applied-id lookup runs AFTER
        // the lock (do it before and this wrong-amount delivery answers 422 although the id was applied
        // while it waited).
        Actors a = actors();
        UUID order = placeOrder(a);
        BigDecimal total = total(order);
        String id = newEventId();
        String wrong = eventBody(id, order, "1.00");
        ExecutorService pool = Executors.newSingleThreadExecutor();
        try (Connection other = lockConnection()) {
            exec(other, "SELECT 1 FROM orders WHERE id = ? FOR NO KEY UPDATE", order);

            Future<ApiResponse> inFlight = pool.submit(() -> sendRaw(wrong, header(now(), wrong)));
            awaitBlocked(ORDER_LOCK_SQL, 1, inFlight);
            // meanwhile another delivery of the same id applies the payment and commits
            insertAppliedRow(other, id, order, total);
            exec(other, "UPDATE orders SET payment_status = 'PAID' WHERE id = ?", order);
            other.commit();

            assertAck(inFlight.get(30, TimeUnit.SECONDS), true);
        } finally {
            pool.shutdownNow();
        }
        assertThat(eventCount(order, "PAYMENT_REJECTED")).isZero();
        assertThat(eventCount(order, "PAYMENT_DUPLICATE_IGNORED")).isEqualTo(1);
        assertThat(payloadOf(order, "PAYMENT_DUPLICATE_IGNORED").get("first_outcome").asString()).isEqualTo("PAID");
        assertThat(eventIdRows(id)).isEqualTo(1);
        assertThat(paymentStatus(order)).isEqualTo("PAID");
    }

    @Test
    void aClaimRacingAnotherOrdersUncommittedClaimOfTheSameIdBecomesADuplicateWhenThatCommits() throws Exception {
        // The only path into insertIfAbsent() == 0: another order's delivery of the same id (not serialised by
        // this order's lock) claimed it but has not committed when this delivery's lookup runs.
        Actors a = actors();
        UUID first = placeOrder(a);
        UUID second = placeOrder(a);
        BigDecimal firstTotal = total(first);
        String id = newEventId();
        String body = eventBody(id, second, total(second).toPlainString());
        Instant before = updatedAt(second);
        ExecutorService pool = Executors.newSingleThreadExecutor();
        try (Connection other = lockConnection()) {
            insertAppliedRow(other, id, first, firstTotal); // uncommitted claim by the other order's delivery

            Future<ApiResponse> inFlight = pool.submit(() -> sendRaw(body, header(now(), body)));
            awaitBlocked(CLAIM_SQL, 1, inFlight); // lookup saw nothing; the INSERT waits on the PK
            other.commit();

            assertAck(inFlight.get(30, TimeUnit.SECONDS), true);
        } finally {
            pool.shutdownNow();
        }
        assertThat(paymentStatus(second)).isEqualTo("PENDING");
        assertThat(updatedAt(second)).isEqualTo(before);
        assertThat(eventCount(second, "PAYMENT_SUCCEEDED")).isZero();
        assertThat(eventCount(second, "PAYMENT_DUPLICATE_IGNORED")).isEqualTo(1);
        assertThat(payloadOf(second, "PAYMENT_DUPLICATE_IGNORED").get("first_outcome").asString()).isEqualTo("PAID");
        assertThat(paymentEventRows(second)).isZero();
        assertThat(jdbc.sql("SELECT order_id FROM payment_events WHERE event_id = :id").param("id", id)
                .query(UUID.class).single()).isEqualTo(first);
    }

    @Test
    void aClaimRacingAnotherOrdersUncommittedClaimOfTheSameIdPaysWhenThatRollsBack() throws Exception {
        Actors a = actors();
        UUID first = placeOrder(a);
        UUID second = placeOrder(a);
        BigDecimal firstTotal = total(first);
        String id = newEventId();
        String body = eventBody(id, second, total(second).toPlainString());
        ExecutorService pool = Executors.newSingleThreadExecutor();
        try (Connection other = lockConnection()) {
            insertAppliedRow(other, id, first, firstTotal);

            Future<ApiResponse> inFlight = pool.submit(() -> sendRaw(body, header(now(), body)));
            awaitBlocked(CLAIM_SQL, 1, inFlight);
            other.rollback(); // the other delivery failed: the id was never applied

            assertAck(inFlight.get(30, TimeUnit.SECONDS), false);
        } finally {
            pool.shutdownNow();
        }
        assertThat(paymentStatus(second)).isEqualTo("PAID");
        assertThat(eventCount(second, "PAYMENT_SUCCEEDED")).isEqualTo(1);
        assertThat(eventCount(second, "PAYMENT_DUPLICATE_IGNORED")).isZero();
        assertThat(outcomeOf(id)).isEqualTo("PAID");
        assertThat(jdbc.sql("SELECT order_id FROM payment_events WHERE event_id = :id").param("id", id)
                .query(UUID.class).single()).isEqualTo(second);
    }

    // ------------------------------------------------------------------ races

    @Test
    void twentyParallelDeliveriesOfOneEventIdGiveOnePaidOneSucceededAndNineteenDuplicates() throws Exception {
        Actors a = actors();
        UUID order = placeOrder(a);
        String id = newEventId();
        String body = eventBody(id, order, total(order).toPlainString());

        List<ApiResponse> results = concurrently(20, () -> sendRaw(body, header(now(), body)));

        assertThat(results).allSatisfy(r -> assertThat(r.status()).as(r.raw()).isEqualTo(200));
        assertThat(results.stream().filter(r -> !r.body().get("duplicate").asBoolean()).count()).isEqualTo(1);
        assertThat(results.stream().filter(r -> r.body().get("duplicate").asBoolean()).count()).isEqualTo(19);
        assertThat(paymentStatus(order)).isEqualTo("PAID");
        assertThat(eventCount(order, "PAYMENT_SUCCEEDED")).isEqualTo(1);
        assertThat(eventCount(order, "PAYMENT_DUPLICATE_IGNORED")).isEqualTo(19);
        assertThat(paymentEventRows(order)).isEqualTo(1);
        assertThat(outcomeOf(id)).isEqualTo("PAID");
    }

    @Test
    void tenParallelDeliveriesWithDifferentEventIdsForOneOrderPayItOnce() throws Exception {
        Actors a = actors();
        UUID order = placeOrder(a);
        String amount = total(order).toPlainString();
        List<String> bodies = java.util.stream.IntStream.range(0, 10)
                .mapToObj(i -> eventBody(newEventId(), order, amount)).collect(Collectors.toList());
        java.util.concurrent.atomic.AtomicInteger next = new java.util.concurrent.atomic.AtomicInteger();

        List<ApiResponse> results = concurrently(10, () -> {
            String body = bodies.get(next.getAndIncrement());
            return sendRaw(body, header(now(), body));
        });

        assertThat(results).allSatisfy(r -> {
            assertThat(r.status()).as(r.raw()).isEqualTo(200);
            assertThat(r.body().get("duplicate").asBoolean()).isFalse(); // every id was new
        });
        assertThat(paymentStatus(order)).isEqualTo("PAID");
        assertThat(eventCount(order, "PAYMENT_SUCCEEDED")).isEqualTo(1);
        assertThat(eventCount(order, "PAYMENT_DUPLICATE_IGNORED")).isEqualTo(9);
        assertThat(paymentEventRows(order)).isEqualTo(10);
        assertThat(jdbc.sql("SELECT count(*) FROM payment_events WHERE order_id = :id AND outcome = 'PAID'")
                .param("id", order).query(Integer.class).single()).isEqualTo(1);
    }

    @Test
    void parallelWrongAmountsOfOneEventIdAreAll422AndNeverClaimTheId() throws Exception {
        Actors a = actors();
        UUID order = placeOrder(a);
        String id = newEventId();
        String body = eventBody(id, order, "1.00");

        List<ApiResponse> results = concurrently(10, () -> sendRaw(body, header(now(), body)));

        assertThat(results).allSatisfy(r -> assertErrorEnvelope(r, 422, "AMOUNT_MISMATCH"));
        assertThat(paymentStatus(order)).isEqualTo("PENDING");
        assertThat(eventCount(order, "PAYMENT_REJECTED")).isEqualTo(10);
        assertThat(eventCount(order, "PAYMENT_DUPLICATE_IGNORED")).isZero();
        assertThat(eventIdRows(id)).isZero();
        assertThat(paymentEventRows(order)).isZero();
    }

    @Test
    void parallelWrongAndRightAmountsOfOneEventIdPayExactlyOnceAndTheAnswersMatchTheLockOrder() throws Exception {
        Actors a = actors();
        UUID order = placeOrder(a);
        String id = newEventId();
        String wrong = eventBody(id, order, "1.00");
        String right = eventBody(id, order, total(order).toPlainString());
        record Sent(boolean right, ApiResponse res) {
        }
        java.util.concurrent.atomic.AtomicInteger next = new java.util.concurrent.atomic.AtomicInteger();

        List<Sent> results = concurrently(20, () -> {
            boolean isRight = next.getAndIncrement() % 2 == 0;
            String body = isRight ? right : wrong;
            return new Sent(isRight, sendRaw(body, header(now(), body)));
        });

        List<ApiResponse> rights = results.stream().filter(Sent::right).map(Sent::res).toList();
        List<ApiResponse> wrongs = results.stream().filter(r -> !r.right()).map(Sent::res).toList();
        assertThat(rights).hasSize(10);
        assertThat(wrongs).hasSize(10);
        // right amount: all 200, exactly one applies it
        assertThat(rights).allSatisfy(r -> assertThat(r.status()).as(r.raw()).isEqualTo(200));
        assertThat(rights.stream().filter(r -> !r.body().get("duplicate").asBoolean()).count()).isEqualTo(1);
        // wrong amount: 422 if it ran before the PAID one, 200 duplicate:true after it; nothing else
        for (ApiResponse r : wrongs) {
            if (r.status() == 422) {
                assertErrorEnvelope(r, 422, "AMOUNT_MISMATCH");
            } else {
                assertAck(r, true);
            }
        }
        long rejected = wrongs.stream().filter(r -> r.status() == 422).count();
        // SQL state agrees with the answers
        assertThat(paymentStatus(order)).isEqualTo("PAID");
        assertThat(eventCount(order, "PAYMENT_SUCCEEDED")).isEqualTo(1);
        assertThat(eventCount(order, "PAYMENT_REJECTED")).isEqualTo((int) rejected);
        assertThat(eventCount(order, "PAYMENT_DUPLICATE_IGNORED")).isEqualTo(9 + (int) (10 - rejected));
        assertThat(paymentEventRows(order)).isEqualTo(1);
        assertThat(eventIdRows(id)).isEqualTo(1);
        assertThat(outcomeOf(id)).isEqualTo("PAID");
        // every rejection was written before the payment, every duplicate after it (order lock = one order)
        Long paidSeq = jdbc.sql("SELECT seq FROM order_events WHERE order_id = :id AND type = 'PAYMENT_SUCCEEDED'")
                .param("id", order).query(Long.class).single();
        assertThat(jdbc.sql("SELECT count(*) FROM order_events WHERE order_id = :id AND type = 'PAYMENT_REJECTED' "
                + "AND seq > :paid").param("id", order).param("paid", paidSeq).query(Integer.class).single()).isZero();
        assertThat(jdbc.sql("SELECT count(*) FROM order_events WHERE order_id = :id "
                + "AND type = 'PAYMENT_DUPLICATE_IGNORED' AND (seq < :paid OR payload->>'first_outcome' <> 'PAID')")
                .param("id", order).param("paid", paidSeq).query(Integer.class).single()).isZero();
    }

    @Test
    void paymentRacingWithAnAcceptAttemptNeverLeavesAnAcceptedUnpaidOrder() throws Exception {
        Actors a = actors();
        List<UUID> orders = new java.util.ArrayList<>();
        for (int round = 0; round < 8; round++) {
            UUID order = placeOrder(a);
            orders.add(order);
            String body = eventBody(newEventId(), order, total(order).toPlainString());
            String hdr = header(now(), body);
            java.util.concurrent.atomic.AtomicInteger which = new java.util.concurrent.atomic.AtomicInteger();

            List<ApiResponse> results = concurrently(2, () -> which.getAndIncrement() == 0
                    ? sendRaw(body, hdr)
                    : setStatus(order, a.restaurantToken(), "ACCEPTED"));

            ApiResponse payment = results.stream().filter(r -> r.body() != null && r.body().has("received"))
                    .findFirst().orElseThrow(() -> new AssertionError("no webhook response: " + results));
            ApiResponse accept = results.stream().filter(r -> r != payment).findFirst().orElseThrow();
            assertAck(payment, false);
            assertThat(paymentStatus(order)).isEqualTo("PAID");
            assertThat(eventCount(order, "PAYMENT_SUCCEEDED")).isEqualTo(1);
            // the HTTP answer and the stored state must agree: 200 <=> ACCEPTED, 409 PAYMENT_REQUIRED <=> still PLACED
            if (accept.status() == 200) {
                assertThat(dbStatus(order)).isEqualTo("ACCEPTED");
                assertThat(eventCount(order, "STATUS_CHANGED")).isEqualTo(1);
            } else {
                assertErrorEnvelope(accept, 409, "PAYMENT_REQUIRED");
                assertThat(dbStatus(order)).isEqualTo("PLACED");
                assertThat(eventCount(order, "STATUS_CHANGED")).isZero();
            }
        }
        // SQL invariant over exactly this test's orders: nothing accepted-or-later without payment
        assertThat(jdbc.sql("SELECT count(*) FROM orders WHERE id IN (:ids) AND status <> 'PLACED' "
                + "AND payment_status <> 'PAID'").param("ids", orders)
                .query(Integer.class).single()).isZero();
    }

    // ------------------------------------------------------------------ logs and docs

    @Test
    void logsNeverContainTheSecretOrASignature(CapturedOutput output) {
        Actors a = actors();
        UUID order = placeOrder(a);
        String body = eventBody(newEventId(), order, total(order).toPlainString());
        long t = now();
        String sig = hmac(WEBHOOK_SECRET, t, body.getBytes(StandardCharsets.UTF_8));
        String forged = hmac("whsec_not_the_secret", t, body.getBytes(StandardCharsets.UTF_8));

        sendRaw(body, "t=" + t + ",v1=" + forged);
        sendRaw(body, "t=" + t + ",v1=" + sig);
        sendRaw(body, "t=" + (t - 1000) + ",v1=" + sig);

        // positive controls: both the success line and the rejection lines must be present, so a log level or
        // wording change cannot make the negative assertions pass vacuously
        assertThat(output.getAll()).contains("event=payment_webhook_processed")
                .contains("event=payment_webhook_rejected reason=INVALID_SIGNATURE")
                .doesNotContain(WEBHOOK_SECRET).doesNotContain(sig).doesNotContain(forged)
                .doesNotContain("v1=" + sig.substring(0, 16)).doesNotContain("v1=" + forged.substring(0, 16));
    }

    @Test
    void docsListTheWebhookWithItsSignatureHeaderAndRequestBody() {
        ApiResponse res = get("/docs/openapi.json", null);

        assertThat(res.status()).isEqualTo(200);
        JsonNode op = res.body().get("paths").get(PATH).get("post");
        assertThat(op).isNotNull();
        boolean hasHeader = false;
        for (JsonNode p : op.get("parameters")) {
            hasHeader |= "X-Signature".equals(p.get("name").asString()) && "header".equals(p.get("in").asString());
        }
        assertThat(hasHeader).as("X-Signature header parameter documented").isTrue();
        assertThat(op.get("description").asString()).contains("MALFORMED_SIGNATURE", "INVALID_SIGNATURE",
                "STALE_WEBHOOK", "AMOUNT_MISMATCH", "duplicate", "does not consume the event id", "max_body_bytes");
        // stable facts only: a request body is documented, and no bearer requirement applies to this operation
        JsonNode content = op.get("requestBody").get("content");
        assertThat(content).as("request body content documented").isNotNull();
        assertThat(content.isEmpty()).as("request body has a media type").isFalse();
        assertThat(content.toString()).contains("\"schema\"");
        // the wire name is snake_case (the schema is documentation-only, so it must say order_id, not orderId)
        boolean orderIdDocumented = false;
        for (JsonNode schema : res.body().get("components").get("schemas")) {
            JsonNode props = schema.get("properties");
            if (props != null && props.has("order_id")) {
                orderIdDocumented = true;
            }
            assertThat(props != null && props.has("orderId")).as("camelCase orderId must not be documented").isFalse();
        }
        assertThat(orderIdDocumented).as("a documented schema has the property order_id").isTrue();
        JsonNode security = op.get("security");
        boolean bearer = false;
        if (security != null) {
            for (JsonNode requirement : security) {
                bearer |= requirement.has("bearerAuth");
            }
        }
        assertThat(bearer).as("webhook must not require a bearer token").isFalse();
    }
}
