package com.tomato.live.orders;

import static org.assertj.core.api.Assertions.assertThat;

import com.tomato.live.common.security.Role;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;

/** GET /api/orders/{id}: ownership per role, 404 / 400 / 401, dispatch sub-state. */
class OrderReadIT extends OrdersITBase {

    private ApiResponse getOrder(UUID id, String token) {
        return get("/api/orders/" + id, token);
    }

    @Test
    void ownerCustomerOwningRestaurantAssignedRiderAndAdminCanRead() {
        Actors a = actors();
        UUID id = placeOrder(a);
        assignRider(id, a.rider());

        for (String token : new String[] {a.customerToken(), a.restaurantToken(), a.riderToken(), adminToken()}) {
            ApiResponse res = getOrder(id, token);
            assertThat(res.status()).as(res.raw()).isEqualTo(200);
            assertThat(res.body().get("id").asString()).isEqualTo(id.toString());
            assertThat(res.body().get("status").asString()).isEqualTo("PLACED");
            assertThat(res.body().get("total").isNumber()).isTrue();
            assertThat(res.body().get("rider_id").asString()).isEqualTo(a.rider().toString());
        }
        // ?access_token= works on GET (SSE clients)
        assertThat(get("/api/orders/" + id + "?access_token=" + a.customerToken(), null).status()).isEqualTo(200);
    }

    @Test
    void everyoneElseGets403() {
        Actors a = actors();
        UUID id = placeOrder(a);
        Actors other = actors();

        assertErrorEnvelope(getOrder(id, other.customerToken()), 403, "FORBIDDEN");
        assertErrorEnvelope(getOrder(id, other.restaurantToken()), 403, "FORBIDDEN");
        // a rider who is not assigned (none is yet), then a different rider once one is
        assertErrorEnvelope(getOrder(id, a.riderToken()), 403, "FORBIDDEN");
        assignRider(id, other.rider());
        assertErrorEnvelope(getOrder(id, a.riderToken()), 403, "FORBIDDEN");
        // the owner's id with another role is not the owner
        assertErrorEnvelope(getOrder(id, tokenFor(a.customer(), Role.RESTAURANT)), 403, "FORBIDDEN");
        assertErrorEnvelope(getOrder(id, tokenFor(a.restaurant(), Role.CUSTOMER)), 403, "FORBIDDEN");
    }

    @Test
    void unknownMalformedAndUnauthenticated() {
        Actors a = actors();
        assertErrorEnvelope(getOrder(UUID.randomUUID(), a.customerToken()), 404, "NOT_FOUND");
        assertErrorEnvelope(getOrder(UUID.randomUUID(), adminToken()), 404, "NOT_FOUND");
        assertErrorEnvelope(get("/api/orders/not-a-uuid", a.customerToken()), 400, "VALIDATION_FAILED");
        UUID id = placeOrder(a);
        assertErrorEnvelope(getOrder(id, null), 401, "UNAUTHENTICATED");
    }

    @Test
    void dispatchSubStateFollowsStatusAndRider() {
        Actors a = actors();
        UUID id = placeOrder(a);
        String admin = adminToken();

        assertThat(dispatch(id, admin).get("state").asString()).isEqualTo("WAITING");
        forceStatus(id, "ACCEPTED");
        assertThat(dispatch(id, admin).get("state").asString()).isEqualTo("WAITING");
        forceStatus(id, "READY");
        assertThat(dispatch(id, admin).get("state").asString()).isEqualTo("SEARCHING");
        assertThat(dispatch(id, admin).get("attempt").asInt()).isZero();
        assignRider(id, a.rider());
        assertThat(dispatch(id, admin).get("state").asString()).isEqualTo("ASSIGNED");
        for (String terminal : new String[] {"PICKED_UP", "DELIVERED", "CANCELLED"}) {
            forceStatus(id, terminal);
            assertThat(dispatch(id, admin).isNull()).as(terminal).isTrue();
        }
    }

    private JsonNode dispatch(UUID id, String token) {
        ApiResponse res = getOrder(id, token);
        assertThat(res.status()).as(res.raw()).isEqualTo(200);
        return res.body().get("dispatch");
    }
}
