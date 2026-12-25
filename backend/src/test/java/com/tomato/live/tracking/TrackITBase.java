package com.tomato.live.tracking;

import com.tomato.live.common.security.Role;
import com.tomato.live.riders.RidersITBase;
import com.tomato.live.testsupport.SseClient;
import com.tomato.live.tracking.service.TrackingHub;
import java.time.Duration;
import java.util.UUID;
import org.springframework.beans.factory.annotation.Autowired;
import tools.jackson.databind.JsonNode;

/** Fixtures of the tracking ITs. Adds no Spring configuration. */
abstract class TrackITBase extends RidersITBase {

    protected static final Duration WAIT = Duration.ofSeconds(10);

    @Autowired
    protected TrackingHub hub;

    /** A READY or PICKED_UP order of a new customer, held by {@code rider} (row, offer, load and Redis set). */
    protected UUID heldOrder(UUID rider, String status) {
        UUID order = insertOrder(insertUser(Role.CUSTOMER), insertRestaurant(), rider, status,
                "track-" + UUID.randomUUID());
        insertOffer(order, rider, "ACCEPTED");
        jdbc.sql("UPDATE riders SET active_load = active_load + 1 WHERE id = :id").param("id", rider).update();
        store.addActiveOrder(rider, order);
        return order;
    }

    protected static String track(UUID order) {
        return "/api/orders/" + order + "/track";
    }

    protected SseClient open(UUID order) {
        UUID customer = jdbc.sql("SELECT customer_id FROM orders WHERE id = :id").param("id", order)
                .query(UUID.class).single();
        return open(order, customer, Role.CUSTOMER);
    }

    protected SseClient open(UUID order, UUID user, Role role) {
        return SseClient.open(port, track(order) + "?access_token=" + tokenFor(user, role));
    }

    /** Opens the customer's stream and waits for its snapshot: from then on it is live. */
    protected SseClient openLive(UUID order) {
        SseClient sse = open(order);
        try {
            sse.await("snapshot", WAIT);
            return sse;
        } catch (AssertionError e) {
            sse.close();
            throw e;
        }
    }

    protected JsonNode data(SseClient.Event e) {
        return jsonMapper.readTree(e.data());
    }

    protected ApiResponse changeStatus(UUID order, String token, String status) {
        return post("/api/orders/" + order + "/status", token, "{\"status\":\"" + status + "\"}");
    }
}
