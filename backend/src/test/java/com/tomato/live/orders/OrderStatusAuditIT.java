package com.tomato.live.orders;

import static org.assertj.core.api.Assertions.assertThat;

import com.tomato.live.common.security.Role;
import java.sql.Connection;
import java.sql.Statement;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;

/**
 * Status endpoint audit: every (edge × role) cell through HTTP with event-log completeness, rejected
 * requests leave the order untouched, stale tokens never 500, the re-check/retry path of
 * {@code OrderService.changeStatus} made deterministic, and a concurrent mixed-move run whose
 * STATUS_CHANGED chain must stay unbroken per order (SQL invariant).
 */
class OrderStatusAuditIT extends OrdersITBase {

    private static final List<String> STATUSES =
            List.of("PLACED", "ACCEPTED", "READY", "PICKED_UP", "DELIVERED", "CANCELLED");
    /** CONTEXT.md §3, written independently of the production table. */
    private static final Map<String, Set<String>> LEGAL = Map.of(
            "PLACED->ACCEPTED", Set.of("RESTAURANT", "ADMIN"),
            "PLACED->CANCELLED", Set.of("CUSTOMER", "RESTAURANT", "ADMIN"),
            "ACCEPTED->READY", Set.of("RESTAURANT", "ADMIN"),
            "ACCEPTED->CANCELLED", Set.of("RESTAURANT", "ADMIN"),
            "READY->PICKED_UP", Set.of("RIDER", "ADMIN"),
            "READY->CANCELLED", Set.of("ADMIN"),
            "PICKED_UP->DELIVERED", Set.of("RIDER", "ADMIN"));
    private static final List<String> ROLES = List.of("CUSTOMER", "RESTAURANT", "RIDER", "ADMIN");

    private record Caller(String role, UUID id, String token) {
    }

    /** The four involved callers of {@code a}'s orders (the rider is assigned by {@link #orderIn}). */
    private Map<String, Caller> callers(Actors a) {
        String admin = adminToken();
        UUID adminId = jdbc.sql("SELECT id FROM users WHERE role = 'ADMIN' AND lower(email) = lower(:e)")
                .param("e", ADMIN_EMAIL).query(UUID.class).single();
        return Map.of(
                "CUSTOMER", new Caller("CUSTOMER", a.customer(), a.customerToken()),
                "RESTAURANT", new Caller("RESTAURANT", a.restaurant(), a.restaurantToken()),
                "RIDER", new Caller("RIDER", a.rider(), a.riderToken()),
                "ADMIN", new Caller("ADMIN", adminId, admin));
    }

    /** Placed through the API, then paid, rider assigned and put in {@code status} by fixtures (no events). */
    private UUID orderIn(Actors a, String status) {
        UUID id = placeOrder(a);
        markPaid(id);
        assignRider(id, a.rider());
        if (!status.equals("PLACED")) {
            forceStatus(id, status);
        }
        return id;
    }

    private List<String> eventTypes(UUID id) {
        return jdbc.sql("SELECT type FROM order_events WHERE order_id = :id ORDER BY seq").param("id", id)
                .query(String.class).list();
    }

    private String snapshot(UUID id, String adminToken) {
        ApiResponse res = get("/api/orders/" + id, adminToken);
        assertThat(res.status()).as(res.raw()).isEqualTo(200);
        return res.raw();
    }

    private List<Map<String, Object>> statusEvents(UUID id) {
        return jdbc.sql("""
                        SELECT from_status, to_status, actor_id, actor_role, payload::text AS payload
                          FROM order_events WHERE order_id = :id AND type = 'STATUS_CHANGED' ORDER BY seq""")
                .param("id", id).query().listOfRows();
    }

    // ------------------------------------------------------------------ every cell, with the log

    @Test
    void everyAllowedActorOnEveryLegalEdgeWritesExactlyOneCompleteStatusChangedEvent() {
        Actors a = actors();
        Map<String, Caller> callers = callers(a);
        String admin = callers.get("ADMIN").token();
        int checked = 0;
        for (Map.Entry<String, Set<String>> edge : LEGAL.entrySet()) {
            String from = edge.getKey().split("->")[0];
            String to = edge.getKey().split("->")[1];
            for (String role : edge.getValue()) {
                Caller c = callers.get(role);
                UUID id = orderIn(a, from);
                ApiResponse before = get("/api/orders/" + id, admin);
                String reason = "reason by " + role;

                ApiResponse res = setStatus(id, c.token(), to, reason);
                String cell = edge.getKey() + " by " + role;
                assertThat(res.status()).as("%s: %s", cell, res.raw()).isEqualTo(200);
                assertThat(res.body().get("status").asString()).isEqualTo(to);
                assertThat(dbStatus(id)).isEqualTo(to);

                // exactly one new event: the STATUS_CHANGED of this move, columns and payload complete
                assertThat(eventTypes(id)).as(cell).containsExactly("ORDER_PLACED", "STATUS_CHANGED");
                Map<String, Object> e = statusEvents(id).getFirst();
                assertThat(e.get("from_status")).as(cell).isEqualTo(from);
                assertThat(e.get("to_status")).as(cell).isEqualTo(to);
                assertThat(e.get("actor_id")).as(cell).isEqualTo(c.id());
                assertThat(e.get("actor_role")).as(cell).isEqualTo(role);
                JsonNode p = jsonMapper.readTree((String) e.get("payload"));
                assertThat(names(p)).as(cell).containsExactlyInAnyOrder("from", "to", "actor_id", "actor_role", "reason");
                assertThat(p.get("from").asString()).isEqualTo(from);
                assertThat(p.get("to").asString()).isEqualTo(to);
                assertThat(p.get("actor_id").asString()).isEqualTo(c.id().toString());
                assertThat(p.get("actor_role").asString()).isEqualTo(role);
                assertThat(p.get("reason").asString()).isEqualTo(reason);

                // the response timeline is the previous timeline plus exactly this event
                JsonNode oldTimeline = before.body().get("timeline");
                JsonNode newTimeline = res.body().get("timeline");
                assertThat(newTimeline.size()).as(cell).isEqualTo(oldTimeline.size() + 1);
                for (int i = 0; i < oldTimeline.size(); i++) {
                    assertThat(newTimeline.get(i)).isEqualTo(oldTimeline.get(i));
                }
                JsonNode last = newTimeline.get(newTimeline.size() - 1);
                assertThat(last.get("type").asString()).isEqualTo("STATUS_CHANGED");
                assertThat(last.get("from_status").asString()).isEqualTo(from);
                assertThat(last.get("to_status").asString()).isEqualTo(to);
                assertThat(last.get("actor_role").asString()).isEqualTo(role);

                // updated_at moves forward on success, created_at never moves
                assertThat(Instant.parse(res.body().get("updated_at").asString()))
                        .as(cell).isAfter(Instant.parse(before.body().get("updated_at").asString()));
                assertThat(res.body().get("created_at")).isEqualTo(before.body().get("created_at"));
                // cancel_reason only on CANCELLED
                if (to.equals("CANCELLED")) {
                    assertThat(res.body().get("cancel_reason").asString()).isEqualTo(reason);
                } else {
                    assertThat(res.body().get("cancel_reason").isNull()).as(cell).isTrue();
                }
                checked++;
            }
        }
        assertThat(checked).isEqualTo(LEGAL.values().stream().mapToInt(Set::size).sum());
    }

    @Test
    void everyInvolvedActorWhoIsNotAllowedOnALegalEdgeGets403AndTheOrderIsUntouched() {
        Actors a = actors();
        Map<String, Caller> callers = callers(a);
        String admin = callers.get("ADMIN").token();
        int checked = 0;
        for (Map.Entry<String, Set<String>> edge : LEGAL.entrySet()) {
            String from = edge.getKey().split("->")[0];
            String to = edge.getKey().split("->")[1];
            for (String role : ROLES) {
                if (edge.getValue().contains(role)) {
                    continue;
                }
                UUID id = orderIn(a, from);
                String before = snapshot(id, admin);
                ApiResponse res = setStatus(id, callers.get(role).token(), to, "nope");
                assertThat(res.status()).as("%s by %s: %s", edge.getKey(), role, res.raw()).isEqualTo(403);
                assertErrorEnvelope(res, 403, "FORBIDDEN");
                assertThat(snapshot(id, admin)).as("%s by %s", edge.getKey(), role).isEqualTo(before);
                assertThat(eventTypes(id)).containsExactly("ORDER_PLACED");
                checked++;
            }
        }
        assertThat(checked).isEqualTo(LEGAL.size() * ROLES.size()
                - LEGAL.values().stream().mapToInt(Set::size).sum());
    }

    @Test
    void illegalEdgesAre409ForEveryInvolvedActorAnd403ForStrangersAndNeverChangeTheOrder() {
        Actors a = actors();
        Actors stranger = actors();
        Map<String, Caller> callers = callers(a);
        String admin = callers.get("ADMIN").token();
        List<String> strangers = List.of(stranger.customerToken(), stranger.restaurantToken(), stranger.riderToken());
        for (String from : STATUSES) {
            UUID id = orderIn(a, from);
            String before = snapshot(id, admin);
            for (String to : STATUSES) {
                if (!LEGAL.containsKey(from + "->" + to)) {
                    for (String role : ROLES) {
                        ApiResponse res = setStatus(id, callers.get(role).token(), to);
                        assertThat(res.status()).as("%s->%s by %s: %s", from, to, role, res.raw()).isEqualTo(409);
                        assertErrorEnvelope(res, 409, "ILLEGAL_TRANSITION");
                    }
                }
                for (String token : strangers) {
                    ApiResponse res = setStatus(id, token, to);
                    assertThat(res.status()).as("%s->%s by a stranger: %s", from, to, res.raw()).isEqualTo(403);
                    assertErrorEnvelope(res, 403, "FORBIDDEN");
                }
            }
            assertThat(snapshot(id, admin)).as("order in %s after every refused move", from).isEqualTo(before);
            assertThat(eventTypes(id)).containsExactly("ORDER_PLACED");
        }
    }

    @Test
    void rejectedRequestsOfEveryKindLeaveTheOrderJsonByteForByteUnchanged() {
        Actors a = actors();
        Actors other = actors();
        String admin = adminToken();
        UUID id = placeOrder(a);   // PLACED, unpaid
        String before = snapshot(id, admin);
        String path = "/api/orders/" + id + "/status";

        assertErrorEnvelope(setStatus(id, a.restaurantToken(), "ACCEPTED"), 409, "PAYMENT_REQUIRED");
        assertErrorEnvelope(setStatus(id, admin, "ACCEPTED"), 409, "PAYMENT_REQUIRED");
        assertErrorEnvelope(setStatus(id, a.customerToken(), "ACCEPTED"), 403, "FORBIDDEN");
        assertErrorEnvelope(setStatus(id, a.restaurantToken(), "DELIVERED"), 409, "ILLEGAL_TRANSITION");
        assertErrorEnvelope(setStatus(id, a.customerToken(), "PLACED"), 409, "ILLEGAL_TRANSITION");
        assertErrorEnvelope(setStatus(id, other.customerToken(), "CANCELLED", "not mine"), 403, "FORBIDDEN");
        assertErrorEnvelope(setStatus(id, other.restaurantToken(), "CANCELLED"), 403, "FORBIDDEN");
        assertErrorEnvelope(post(path, a.customerToken(), "{\"status\":\"COOKING\"}"), 400, "VALIDATION_FAILED");
        assertErrorEnvelope(post(path, a.customerToken(), "{\"reason\":\"no status\"}"), 400, "VALIDATION_FAILED");
        assertErrorEnvelope(post(path, a.customerToken(),
                json(Map.of("status", "CANCELLED", "reason", "x".repeat(501)))), 400, "VALIDATION_FAILED");
        assertErrorEnvelope(post(path, a.customerToken(), "not json"), 400, "VALIDATION_FAILED");
        assertErrorEnvelope(setStatus(id, null, "CANCELLED"), 401, "UNAUTHENTICATED");
        assertErrorEnvelope(setStatus(id, "not.a.jwt", "CANCELLED"), 401, "UNAUTHENTICATED");

        assertThat(snapshot(id, admin)).isEqualTo(before);
        assertThat(eventTypes(id)).containsExactly("ORDER_PLACED");
    }

    @Test
    void staleTokensOfEveryRoleNeverCauseA500() {
        Actors a = actors();
        String admin = adminToken();
        UUID id = placeOrder(a);
        String before = snapshot(id, admin);
        // valid signature, no users row (e.g. issued before a DB reset)
        for (Role role : List.of(Role.CUSTOMER, Role.RESTAURANT, Role.RIDER)) {
            String stale = tokenFor(UUID.randomUUID(), role);
            assertErrorEnvelope(get("/api/orders/" + id, stale), 403, "FORBIDDEN");
            assertErrorEnvelope(setStatus(id, stale, "CANCELLED"), 403, "FORBIDDEN");
            assertErrorEnvelope(setStatus(id, stale, "ACCEPTED"), 403, "FORBIDDEN");
            assertErrorEnvelope(setStatus(UUID.randomUUID(), stale, "CANCELLED"), 404, "NOT_FOUND");
        }
        assertThat(snapshot(id, admin)).isEqualTo(before);
        assertThat(eventTypes(id)).containsExactly("ORDER_PLACED");

        // A stale ADMIN token: today it is accepted (tokens are not tied to a users row; see HANDOFF).
        // Whatever the policy, it must never be a 500.
        ApiResponse res = setStatus(id, tokenFor(UUID.randomUUID(), Role.ADMIN), "CANCELLED");
        assertThat(res.status()).as(res.raw()).isIn(200, 403);
        if (res.status() == 403) {
            assertErrorEnvelope(res, 403, "FORBIDDEN");
        }
    }

    // ------------------------------------------------------------------ re-check / retry path

    /**
     * Deterministic version of "the row changed between my read and my conditional UPDATE": request 1
     * commits its UPDATE only after request 2 has read the old status and is blocked on the row.
     * A test transaction holding {@code LOCK TABLE order_events} keeps request 1 between its UPDATE and
     * its event insert (row locked, uncommitted).
     */
    private ApiResponse[] raceAfterRead(UUID id, String firstToken, String firstTo, String secondToken,
                                        String secondTo) throws Exception {
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try (Connection lock = lockConnection(); Statement st = lock.createStatement()) {
            st.execute("LOCK TABLE order_events IN EXCLUSIVE MODE");
            Future<ApiResponse> first = pool.submit(() -> setStatus(id, firstToken, firstTo));
            awaitBlocked("INSERT INTO order_events (", 1, first);   // UPDATE done, not committed
            Future<ApiResponse> second = pool.submit(() -> setStatus(id, secondToken, secondTo));
            awaitBlocked("UPDATE orders", 1, first, second);           // read the old status, waits on the row
            lock.rollback();
            return new ApiResponse[] {first.get(30, TimeUnit.SECONDS), second.get(30, TimeUnit.SECONDS)};
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void cancelThatLosesTheRaceToItsOwnAcceptIsRecheckedAndStillSucceedsFromAccepted() throws Exception {
        Actors a = actors();
        UUID id = placeOrder(a);
        markPaid(id);

        ApiResponse[] r = raceAfterRead(id, a.restaurantToken(), "ACCEPTED", a.restaurantToken(), "CANCELLED");

        assertThat(r[0].status()).as(r[0].raw()).isEqualTo(200);
        assertThat(r[0].body().get("status").asString()).isEqualTo("ACCEPTED");
        assertThat(r[1].status()).as("retried from ACCEPTED: %s", r[1].raw()).isEqualTo(200);
        assertThat(r[1].body().get("status").asString()).isEqualTo("CANCELLED");
        assertThat(dbStatus(id)).isEqualTo("CANCELLED");
        List<Map<String, Object>> events = statusEvents(id);
        assertThat(events).extracting(e -> e.get("from_status") + "->" + e.get("to_status"))
                .containsExactly("PLACED->ACCEPTED", "ACCEPTED->CANCELLED");
        assertThat(events).extracting(e -> e.get("actor_role")).containsOnly("RESTAURANT");
        JsonNode p = jsonMapper.readTree((String) events.get(1).get("payload"));
        assertThat(p.get("from").asString()).as("the payload names the state it really left").isEqualTo("ACCEPTED");
        assertThat(eventTypes(id)).containsExactly("ORDER_PLACED", "STATUS_CHANGED", "STATUS_CHANGED");
    }

    @Test
    void cancelThatLosesTheRaceAndIsNoLongerAllowedGetsThePreciseErrorAndWritesNothing() throws Exception {
        Actors a = actors();
        UUID id = placeOrder(a);
        markPaid(id);

        // customer may cancel PLACED but not ACCEPTED: the re-check must answer 403, not 200 or a generic 409
        ApiResponse[] r = raceAfterRead(id, a.restaurantToken(), "ACCEPTED", a.customerToken(), "CANCELLED");

        assertThat(r[0].status()).as(r[0].raw()).isEqualTo(200);
        assertErrorEnvelope(r[1], 403, "FORBIDDEN");
        assertThat(dbStatus(id)).isEqualTo("ACCEPTED");
        assertThat(statusEvents(id)).extracting(e -> e.get("from_status") + "->" + e.get("to_status"))
                .containsExactly("PLACED->ACCEPTED");
    }

    @Test
    void sameMoveThatLosesTheRaceIsA409IllegalTransitionAndWritesNothing() throws Exception {
        Actors a = actors();
        UUID id = placeOrder(a);
        markPaid(id);

        ApiResponse[] r = raceAfterRead(id, a.restaurantToken(), "ACCEPTED", adminToken(), "ACCEPTED");

        assertThat(r[0].status()).as(r[0].raw()).isEqualTo(200);
        assertErrorEnvelope(r[1], 409, "ILLEGAL_TRANSITION");
        assertThat(statusEvents(id)).hasSize(1);
    }

    // ------------------------------------------------------------------ chaos: unbroken chain

    @Test
    void concurrentMixedMovesOnManyOrdersKeepAnUnbrokenEventChainPerOrder() throws Exception {
        Actors a = actors();
        String admin = adminToken();
        record Move(UUID order, String token, String to) {
        }
        List<UUID> ids = new ArrayList<>();
        List<Move> moves = new ArrayList<>();
        for (int i = 0; i < 12; i++) {
            UUID id = placeOrder(a);
            markPaid(id);
            assignRider(id, a.rider());
            ids.add(id);
            for (int copy = 0; copy < 2; copy++) {
                moves.add(new Move(id, a.restaurantToken(), "ACCEPTED"));
                moves.add(new Move(id, a.restaurantToken(), "READY"));
                moves.add(new Move(id, a.riderToken(), "PICKED_UP"));
                moves.add(new Move(id, a.riderToken(), "DELIVERED"));
                moves.add(new Move(id, a.customerToken(), "CANCELLED"));
                moves.add(new Move(id, a.restaurantToken(), "CANCELLED"));
                moves.add(new Move(id, admin, "CANCELLED"));
            }
        }

        Map<UUID, List<ApiResponse>> successes = new HashMap<>();
        ids.forEach(id -> successes.put(id, new ArrayList<>()));
        Random random = new Random(42);
        ExecutorService pool = Executors.newFixedThreadPool(32);
        try {
            for (int round = 0; round < 4; round++) {
                List<Move> shuffled = new ArrayList<>(moves);
                Collections.shuffle(shuffled, random);
                CountDownLatch start = new CountDownLatch(1);
                List<Future<ApiResponse>> futures = new ArrayList<>();
                for (Move m : shuffled) {
                    futures.add(pool.submit(() -> {
                        start.await();
                        return setStatus(m.order(), m.token(), m.to());
                    }));
                }
                start.countDown();
                for (int i = 0; i < shuffled.size(); i++) {
                    ApiResponse res = futures.get(i).get(60, TimeUnit.SECONDS);
                    switch (res.status()) {
                        case 200 -> successes.get(shuffled.get(i).order()).add(res);
                        case 403 -> assertErrorEnvelope(res, 403, "FORBIDDEN");
                        case 409 -> assertErrorEnvelope(res, 409, "ILLEGAL_TRANSITION");
                        default -> throw new AssertionError("unexpected " + res.status() + ": " + res.raw());
                    }
                }
            }
        } finally {
            pool.shutdownNow();
        }

        for (UUID id : ids) {
            List<Map<String, Object>> events = statusEvents(id);
            assertThat(events).as("order %s made progress", id).isNotEmpty();
            assertThat(events).as("one STATUS_CHANGED per 200").hasSameSizeAs(successes.get(id));
            String state = "PLACED";
            for (Map<String, Object> e : events) {
                String from = (String) e.get("from_status");
                String to = (String) e.get("to_status");
                assertThat(from).as("chain of %s", id).isEqualTo(state);
                assertThat(LEGAL).as("edge %s->%s of %s", from, to, id).containsKey(from + "->" + to);
                assertThat(LEGAL.get(from + "->" + to)).as("actor of %s->%s", from, to)
                        .contains((String) e.get("actor_role"));
                assertThat(e.get("actor_id")).isNotNull();
                JsonNode p = jsonMapper.readTree((String) e.get("payload"));
                assertThat(p.get("from").asString()).isEqualTo(from);
                assertThat(p.get("to").asString()).isEqualTo(to);
                state = to;
            }
            assertThat(dbStatus(id)).as("final status of %s = last event", id).isEqualTo(state);
            assertThat(successes.get(id)).extracting(r -> r.body().get("status").asString())
                    .as("each 200 reports the status its own event moved to")
                    .containsExactlyInAnyOrderElementsOf(events.stream().map(e -> (String) e.get("to_status")).toList());
        }
    }
}
