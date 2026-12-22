package com.tomato.live.orders;

import static org.assertj.core.api.Assertions.assertThat;

import com.tomato.live.common.security.Role;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;

/** POST /api/orders/{id}/status through HTTP: the CONTEXT.md §3 state machine, actors, guards, races. */
class OrderStatusIT extends OrdersITBase {

    private static final String[] STATUSES = {"PLACED", "ACCEPTED", "READY", "PICKED_UP", "DELIVERED", "CANCELLED"};
    private static final List<String> LEGAL = List.of(
            "PLACED->ACCEPTED", "PLACED->CANCELLED", "ACCEPTED->READY", "ACCEPTED->CANCELLED",
            "READY->PICKED_UP", "READY->CANCELLED", "PICKED_UP->DELIVERED");

    private int statusChangedCount(UUID id) {
        return eventCount(id, "STATUS_CHANGED");
    }

    /** An order in {@code status}, paid, with the actors' rider assigned (so no guard interferes). */
    private UUID orderIn(Actors a, String status) {
        UUID id = placeOrder(a);
        markPaid(id);
        assignRider(id, a.rider());
        if (!status.equals("PLACED")) {
            forceStatus(id, status);
        }
        return id;
    }

    @Test
    void happyPathPlacedToDeliveredWithTimeline() {
        Actors a = actors();
        UUID id = placeOrder(a);
        markPaid(id);   // step 3 (webhook) will do this

        ApiResponse accepted = setStatus(id, a.restaurantToken(), "ACCEPTED");
        assertThat(accepted.status()).as(accepted.raw()).isEqualTo(200);
        assertThat(accepted.body().get("status").asString()).isEqualTo("ACCEPTED");
        assertThat(accepted.body().get("payment_status").asString()).isEqualTo("PAID");
        assertThat(accepted.body().get("dispatch").get("state").asString()).isEqualTo("WAITING");
        assertThat(Instant.parse(accepted.body().get("updated_at").asString()))
                .isAfter(Instant.parse(accepted.body().get("created_at").asString()));

        ApiResponse ready = setStatus(id, a.restaurantToken(), "READY");
        assertThat(ready.status()).as(ready.raw()).isEqualTo(200);
        assertThat(ready.body().get("status").asString()).isEqualTo("READY");
        assertThat(ready.body().get("dispatch").get("state").asString()).isEqualTo("SEARCHING");

        assignRider(id, a.rider());   // step 5 (offer accept) will do this

        ApiResponse picked = setStatus(id, a.riderToken(), "PICKED_UP");
        assertThat(picked.status()).as(picked.raw()).isEqualTo(200);
        assertThat(picked.body().get("status").asString()).isEqualTo("PICKED_UP");
        assertThat(picked.body().get("rider_id").asString()).isEqualTo(a.rider().toString());
        assertThat(picked.body().get("dispatch").isNull()).isTrue();

        ApiResponse delivered = setStatus(id, a.riderToken(), "DELIVERED");
        assertThat(delivered.status()).as(delivered.raw()).isEqualTo(200);
        JsonNode o = delivered.body();
        assertThat(o.get("status").asString()).isEqualTo("DELIVERED");
        assertThat(dbStatus(id)).isEqualTo("DELIVERED");

        JsonNode timeline = o.get("timeline");
        assertThat(timeline).extracting(e -> e.get("type").asString()).containsExactly(
                "ORDER_PLACED", "STATUS_CHANGED", "STATUS_CHANGED", "STATUS_CHANGED", "STATUS_CHANGED");
        String[][] moves = {{"PLACED", "ACCEPTED", "RESTAURANT"}, {"ACCEPTED", "READY", "RESTAURANT"},
                {"READY", "PICKED_UP", "RIDER"}, {"PICKED_UP", "DELIVERED", "RIDER"}};
        Instant previous = Instant.parse(timeline.get(0).get("at").asString());
        for (int i = 0; i < moves.length; i++) {
            JsonNode e = timeline.get(i + 1);
            assertThat(e.get("from_status").asString()).isEqualTo(moves[i][0]);
            assertThat(e.get("to_status").asString()).isEqualTo(moves[i][1]);
            assertThat(e.get("actor_role").asString()).isEqualTo(moves[i][2]);
            JsonNode p = e.get("payload");
            assertThat(p.get("from").asString()).isEqualTo(moves[i][0]);
            assertThat(p.get("to").asString()).isEqualTo(moves[i][1]);
            assertThat(p.get("actor_role").asString()).isEqualTo(moves[i][2]);
            String actorId = moves[i][2].equals("RIDER") ? a.rider().toString() : a.restaurant().toString();
            assertThat(p.get("actor_id").asString()).isEqualTo(actorId);
            assertThat(p.has("reason")).isFalse();
            Instant at = Instant.parse(e.get("at").asString());
            assertThat(at).isAfterOrEqualTo(previous);
            previous = at;
        }
        // the DB row matches the event columns too
        assertThat(jdbc.sql("SELECT count(*) FROM order_events WHERE order_id = :id AND type = 'STATUS_CHANGED' "
                        + "AND actor_id IS NOT NULL AND from_status IS NOT NULL AND to_status IS NOT NULL")
                .param("id", id).query(Integer.class).single()).isEqualTo(4);
    }

    @Test
    void adminCanDriveEveryLegalMove() {
        Actors a = actors();
        String admin = adminToken();
        UUID id = placeOrder(a);
        markPaid(id);
        assertThat(setStatus(id, admin, "ACCEPTED").status()).isEqualTo(200);
        assertThat(setStatus(id, admin, "READY").status()).isEqualTo(200);
        assignRider(id, a.rider());
        assertThat(setStatus(id, admin, "PICKED_UP").status()).isEqualTo(200);
        ApiResponse done = setStatus(id, admin, "DELIVERED");
        assertThat(done.status()).as(done.raw()).isEqualTo(200);
        assertThat(done.body().get("timeline").get(4).get("actor_role").asString()).isEqualTo("ADMIN");
    }

    @Test
    void acceptWhileUnpaidIs409PaymentRequired() {
        Actors a = actors();
        UUID id = placeOrder(a);
        assertErrorEnvelope(setStatus(id, a.restaurantToken(), "ACCEPTED"), 409, "PAYMENT_REQUIRED");
        assertErrorEnvelope(setStatus(id, adminToken(), "ACCEPTED"), 409, "PAYMENT_REQUIRED");
        jdbc.sql("UPDATE orders SET payment_status = 'FAILED' WHERE id = :id").param("id", id).update();
        assertErrorEnvelope(setStatus(id, a.restaurantToken(), "ACCEPTED"), 409, "PAYMENT_REQUIRED");
        assertThat(dbStatus(id)).isEqualTo("PLACED");
        assertThat(statusChangedCount(id)).isZero();
    }

    @Test
    void everyIllegalTransitionIs409AndChangesNothing() {
        Actors a = actors();
        String admin = adminToken();   // admin is allowed on every legal edge, so only legality is tested
        int checked = 0;
        for (String from : STATUSES) {
            for (String to : STATUSES) {
                if (LEGAL.contains(from + "->" + to)) {
                    continue;
                }
                UUID id = orderIn(a, from);
                ApiResponse res = setStatus(id, admin, to);
                assertErrorEnvelope(res, 409, "ILLEGAL_TRANSITION");
                assertThat(res.error().get("details").get("from").asString()).isEqualTo(from);
                assertThat(res.error().get("details").get("to").asString()).isEqualTo(to);
                assertThat(dbStatus(id)).as("%s->%s", from, to).isEqualTo(from);
                assertThat(statusChangedCount(id)).isZero();
                checked++;
            }
        }
        assertThat(checked).isEqualTo(36 - LEGAL.size());
    }

    @Test
    void adminCannotPickUpWithoutAnAssignedRider() {
        Actors a = actors();
        UUID id = placeOrder(a);
        forceStatus(id, "READY");
        assertErrorEnvelope(setStatus(id, adminToken(), "PICKED_UP"), 409, "ILLEGAL_TRANSITION");
        assertThat(dbStatus(id)).isEqualTo("READY");
    }

    @Test
    void wrongActorIs403AndChangesNothing() {
        Actors a = actors();
        Actors other = actors();
        String otherRider = tokenFor(insertRider(2), Role.RIDER);
        record Case(String from, String to, String token, String who) {
        }
        List<Case> cases = new ArrayList<>(List.of(
                new Case("PLACED", "ACCEPTED", a.customerToken(), "owner customer"),
                new Case("PLACED", "ACCEPTED", other.restaurantToken(), "other restaurant"),
                new Case("PLACED", "ACCEPTED", a.riderToken(), "assigned rider"),
                new Case("PLACED", "CANCELLED", other.customerToken(), "other customer"),
                new Case("PLACED", "CANCELLED", other.restaurantToken(), "other restaurant"),
                new Case("PLACED", "CANCELLED", a.riderToken(), "assigned rider"),
                new Case("ACCEPTED", "READY", a.customerToken(), "owner customer"),
                new Case("ACCEPTED", "READY", other.restaurantToken(), "other restaurant"),
                new Case("ACCEPTED", "READY", a.riderToken(), "assigned rider"),
                new Case("ACCEPTED", "CANCELLED", a.customerToken(), "owner customer"),
                new Case("ACCEPTED", "CANCELLED", other.restaurantToken(), "other restaurant"),
                new Case("READY", "PICKED_UP", a.restaurantToken(), "owner restaurant"),
                new Case("READY", "PICKED_UP", a.customerToken(), "owner customer"),
                new Case("READY", "PICKED_UP", otherRider, "unassigned rider"),
                new Case("READY", "CANCELLED", a.customerToken(), "owner customer"),
                new Case("READY", "CANCELLED", a.restaurantToken(), "owner restaurant"),
                new Case("READY", "CANCELLED", a.riderToken(), "assigned rider"),
                new Case("PICKED_UP", "DELIVERED", a.restaurantToken(), "owner restaurant"),
                new Case("PICKED_UP", "DELIVERED", a.customerToken(), "owner customer"),
                new Case("PICKED_UP", "DELIVERED", otherRider, "unassigned rider")));
        for (Case c : cases) {
            UUID id = orderIn(a, c.from());
            ApiResponse res = setStatus(id, c.token(), c.to());
            assertThat(res.status()).as("%s->%s by %s: %s", c.from(), c.to(), c.who(), res.raw()).isEqualTo(403);
            assertErrorEnvelope(res, 403, "FORBIDDEN");
            assertThat(dbStatus(id)).isEqualTo(c.from());
            assertThat(statusChangedCount(id)).isZero();
        }
        // a rider cannot pick up a READY order before one is assigned
        UUID unassigned = placeOrder(a);
        forceStatus(unassigned, "READY");
        assertErrorEnvelope(setStatus(unassigned, a.riderToken(), "PICKED_UP"), 403, "FORBIDDEN");
    }

    @Test
    void cancellationRulesPerRole() {
        Actors a = actors();
        String admin = adminToken();

        // PLACED: customer (owner), restaurant (owner), admin
        for (String token : new String[] {a.customerToken(), a.restaurantToken(), admin}) {
            UUID id = placeOrder(a);
            ApiResponse res = setStatus(id, token, "CANCELLED", "changed my mind");
            assertThat(res.status()).as(res.raw()).isEqualTo(200);
            assertThat(res.body().get("status").asString()).isEqualTo("CANCELLED");
            assertThat(res.body().get("cancel_reason").asString()).isEqualTo("changed my mind");
            assertThat(res.body().get("dispatch").isNull()).isTrue();
            JsonNode last = res.body().get("timeline").get(res.body().get("timeline").size() - 1);
            assertThat(last.get("to_status").asString()).isEqualTo("CANCELLED");
            assertThat(last.get("payload").get("reason").asString()).isEqualTo("changed my mind");
        }
        // ACCEPTED: restaurant (owner), admin
        for (String token : new String[] {a.restaurantToken(), admin}) {
            UUID id = orderIn(a, "ACCEPTED");
            assertThat(setStatus(id, token, "CANCELLED").status()).isEqualTo(200);
            assertThat(dbStatus(id)).isEqualTo("CANCELLED");
        }
        // READY: admin only (rider assigned; release is step 5's listener)
        UUID ready = orderIn(a, "READY");
        ApiResponse res = setStatus(ready, admin, "CANCELLED", "kitchen fire");
        assertThat(res.status()).as(res.raw()).isEqualTo(200);
        assertThat(jdbc.sql("SELECT cancel_reason FROM orders WHERE id = :id").param("id", ready)
                .query(String.class).single()).isEqualTo("kitchen fire");
        // no cancellation after pick-up, and terminal states stay terminal
        for (String from : new String[] {"PICKED_UP", "DELIVERED", "CANCELLED"}) {
            UUID id = orderIn(a, from);
            assertErrorEnvelope(setStatus(id, admin, "CANCELLED"), 409, "ILLEGAL_TRANSITION");
        }
        // a cancel without reason leaves cancel_reason null
        UUID noReason = placeOrder(a);
        ApiResponse plain = setStatus(noReason, a.customerToken(), "CANCELLED");
        assertThat(plain.body().get("cancel_reason").isNull()).isTrue();
    }

    @Test
    void reasonIsIgnoredOnNonCancelMoves() {
        Actors a = actors();
        UUID id = placeOrder(a);
        markPaid(id);
        ApiResponse res = setStatus(id, a.restaurantToken(), "ACCEPTED", "on it");
        assertThat(res.status()).isEqualTo(200);
        assertThat(res.body().get("cancel_reason").isNull()).isTrue();
        assertThat(res.body().get("timeline").get(1).get("payload").get("reason").asString()).isEqualTo("on it");
    }

    @Test
    void badRequestsAndUnknownOrders() {
        Actors a = actors();
        UUID id = placeOrder(a);
        assertErrorEnvelope(post("/api/orders/" + id + "/status", a.customerToken(), "{\"status\":\"COOKING\"}"),
                400, "VALIDATION_FAILED");
        assertErrorEnvelope(post("/api/orders/" + id + "/status", a.customerToken(), "{}"), 400, "VALIDATION_FAILED");
        assertErrorEnvelope(post("/api/orders/" + id + "/status", a.customerToken(),
                json(Map.of("status", "CANCELLED", "reason", "x".repeat(501)))), 400, "VALIDATION_FAILED");
        assertErrorEnvelope(post("/api/orders/not-a-uuid/status", a.customerToken(), "{\"status\":\"CANCELLED\"}"),
                400, "VALIDATION_FAILED");
        assertErrorEnvelope(setStatus(UUID.randomUUID(), adminToken(), "CANCELLED"), 404, "NOT_FOUND");
        assertErrorEnvelope(setStatus(id, null, "CANCELLED"), 401, "UNAUTHENTICATED");
        // the status word is case-insensitive (lenient parsing)
        ApiResponse lower = setStatus(id, a.customerToken(), "cancelled");
        assertThat(lower.status()).as(lower.raw()).isEqualTo(200);
        assertThat(lower.body().get("status").asString()).isEqualTo("CANCELLED");
    }

    @Test
    void tenParallelAcceptsGiveExactlyOne200AndOneEvent() throws Exception {
        Actors a = actors();
        UUID id = placeOrder(a);
        markPaid(id);

        List<ApiResponse> responses = concurrently(10, () -> setStatus(id, a.restaurantToken(), "ACCEPTED"));

        assertThat(responses.stream().filter(r -> r.status() == 200).count()).isEqualTo(1);
        assertThat(responses.stream().filter(r -> r.status() != 200))
                .hasSize(9)
                .allSatisfy(r -> {
                    assertThat(r.status()).isEqualTo(409);
                    assertThat(r.errorCode()).isEqualTo("ILLEGAL_TRANSITION");
                });
        assertThat(dbStatus(id)).isEqualTo("ACCEPTED");
        assertThat(statusChangedCount(id)).isEqualTo(1);
    }

    @Test
    void racingCancelAndAcceptLeaveExactlyOneChange() throws Exception {
        for (int round = 0; round < 5; round++) {
            Actors a = actors();
            UUID id = placeOrder(a);
            markPaid(id);
            AtomicInteger turn = new AtomicInteger();
            List<ApiResponse> responses = concurrently(2, () -> turn.getAndIncrement() == 0
                    ? setStatus(id, a.restaurantToken(), "ACCEPTED")
                    : setStatus(id, a.customerToken(), "CANCELLED"));
            assertThat(responses.stream().filter(r -> r.status() == 200).count()).as("round %d", round).isEqualTo(1);
            // the loser sees the winner's state: cancel after accept is 403 for a customer, accept after cancel 409
            assertThat(responses.stream().filter(r -> r.status() != 200))
                    .allSatisfy(r -> assertThat(r.status()).isIn(403, 409));
            assertThat(statusChangedCount(id)).isEqualTo(1);
            assertThat(dbStatus(id)).isIn("ACCEPTED", "CANCELLED");
        }
    }
}
