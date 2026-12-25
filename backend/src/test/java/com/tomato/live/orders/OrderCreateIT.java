package com.tomato.live.orders;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.within;

import com.tomato.live.common.geo.Geo;
import com.tomato.live.common.security.Role;
import com.tomato.live.orders.dto.OrderDtos;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpMethod;
import tools.jackson.databind.JsonNode;

/** POST /api/orders through HTTP: shape, lenient body, validation, actors, idempotency. */
class OrderCreateIT extends OrdersITBase {

    private static final double R_LAT = 12.97;   // IntegrationTestBase.insertRestaurant
    private static final double R_LNG = 77.59;

    private static String key() {
        return "key-" + UUID.randomUUID();
    }

    @Test
    void firstCreateIs201WithFullOrderJsonLocationAndOrderPlacedEvent() {
        Actors a = actors();
        ApiResponse res = createOrder(a.customerToken(), key(), """
                {"restaurant_id":"%s","items":[{"name":"Dosa","qty":2,"price":120}],
                 "delivery":{"lat":12.99,"lng":77.59,"address":"1 MG Road"}}""".formatted(a.restaurant()));

        assertThat(res.status()).as(res.raw()).isEqualTo(201);
        JsonNode o = res.body();
        assertThat(names(o)).containsExactlyInAnyOrder("id", "status", "total", "payment_status", "customer_id",
                "restaurant_id", "rider_id", "items", "subtotal", "delivery_fee", "surge_multiplier", "dropoff",
                "promised_at", "eta_seconds", "dispatch", "batched", "batch_with", "cancel_reason", "created_at", "updated_at", "timeline");
        UUID id = UUID.fromString(o.get("id").asString());
        assertThat(res.headers().getLocation()).isNotNull();
        assertThat(res.headers().getLocation().getPath()).isEqualTo("/api/orders/" + id);
        assertThat(res.headers().getFirst("Idempotent-Replayed")).isNull();

        assertThat(o.get("status").asString()).isEqualTo("PLACED");
        assertThat(o.get("payment_status").asString()).isEqualTo("PENDING");
        assertThat(o.get("customer_id").asString()).isEqualTo(a.customer().toString());
        assertThat(o.get("restaurant_id").asString()).isEqualTo(a.restaurant().toString());
        assertThat(o.get("rider_id").isNull()).isTrue();
        assertThat(o.get("eta_seconds").isNull()).isTrue();
        assertThat(o.get("cancel_reason").isNull()).isTrue();
        assertThat(o.get("dispatch").get("state").asString()).isEqualTo("WAITING");
        assertThat(o.get("dispatch").get("attempt").asInt()).isZero();

        // items and money: 2 × 120 = 240; 0.02° lat ≈ 2.2239 km → fee 25 + 17.79 = 42.79
        JsonNode item = o.get("items").get(0);
        assertThat(o.get("items")).hasSize(1);
        assertThat(item.get("name").asString()).isEqualTo("Dosa");
        assertThat(item.get("qty").asInt()).isEqualTo(2);
        assertThat(item.get("unit_price").decimalValue()).isEqualByComparingTo("120.00");
        assertThat(o.get("subtotal").decimalValue()).isEqualByComparingTo("240.00");
        assertThat(o.get("delivery_fee").decimalValue()).isEqualByComparingTo("42.79");
        assertThat(o.get("surge_multiplier").decimalValue()).isEqualByComparingTo("1.00");
        assertThat(o.get("total").decimalValue()).isEqualByComparingTo("282.79");
        assertThat(o.get("total").isNumber()).isTrue();
        assertThat(o.get("dropoff").get("lat").asDouble()).isEqualTo(12.99);
        assertThat(o.get("dropoff").get("lng").asDouble()).isEqualTo(77.59);
        assertThat(o.get("dropoff").get("address").asString()).isEqualTo("1 MG Road");

        // promised_at = DB now + 15 min prep + 400 s travel + 5 min buffer
        Instant created = Instant.parse(o.get("created_at").asString());
        Instant promised = Instant.parse(o.get("promised_at").asString());
        assertThat(Duration.between(created, promised).toSeconds()).isBetween(1_600L, 1_605L);

        JsonNode timeline = o.get("timeline");
        assertThat(timeline).hasSize(1);
        JsonNode placed = timeline.get(0);
        assertThat(names(placed)).containsExactlyInAnyOrder("type", "at", "from_status", "to_status", "actor_role",
                "payload");
        assertThat(placed.get("type").asString()).isEqualTo("ORDER_PLACED");
        assertThat(placed.get("from_status").isNull()).isTrue();
        assertThat(placed.get("to_status").asString()).isEqualTo("PLACED");
        assertThat(placed.get("actor_role").asString()).isEqualTo("CUSTOMER");
        assertThat(placed.get("at").asString()).isNotBlank();
        assertThat(money(placed.get("payload").get("total"))).isEqualByComparingTo("282.79");   // number or 2-dp string
        assertThat(placed.get("payload").get("idempotency_key")).isNotNull();

        Map<String, Object> row = jdbc.sql("""
                        SELECT total, request_hash, dropoff_address, idempotency_key, status, payment_status
                        FROM orders WHERE id = :id""").param("id", id).query().singleRow();
        assertThat((BigDecimal) row.get("total")).isEqualByComparingTo("282.79");
        assertThat((String) row.get("request_hash")).matches("[0-9a-f]{64}");
        assertThat(row.get("dropoff_address")).isEqualTo("1 MG Road");
        assertThat(row.get("status")).isEqualTo("PLACED");
        assertThat(row.get("payment_status")).isEqualTo("PENDING");
        assertThat(eventCount(id, "ORDER_PLACED")).isEqualTo(1);
    }

    @Test
    void noItemsAndNoDropoffUseDefaultMealAndRandomPointOneToFourKm() {
        Actors a = actors();
        for (String body : List.of("{\"restaurant_id\":\"%s\"}", "{\"restaurant_id\":\"%s\",\"items\":[]}")) {
            ApiResponse res = createOrder(a.customerToken(), key(), body.formatted(a.restaurant()));
            assertThat(res.status()).as(res.raw()).isEqualTo(201);
            JsonNode o = res.body();
            assertThat(o.get("items")).hasSize(1);
            assertThat(o.get("items").get(0).get("name").asString()).isEqualTo("Meal");
            assertThat(o.get("items").get(0).get("qty").asInt()).isEqualTo(1);
            assertThat(o.get("items").get(0).get("unit_price").decimalValue()).isEqualByComparingTo("200.00");
            assertThat(o.get("subtotal").decimalValue()).isEqualByComparingTo("200.00");

            double lat = o.get("dropoff").get("lat").asDouble();
            double lng = o.get("dropoff").get("lng").asDouble();
            double d = Geo.distanceMeters(R_LAT, R_LNG, lat, lng);
            assertThat(d).isBetween(995.0, 4_005.0);
            assertThat(o.get("dropoff").get("address").isNull()).isTrue();
            BigDecimal expectedFee = new BigDecimal("25.00").add(new BigDecimal("8.00")
                    .multiply(BigDecimal.valueOf(d).movePointLeft(3))).setScale(2, RoundingMode.HALF_UP);
            assertThat(o.get("delivery_fee").decimalValue()).isCloseTo(expectedFee, within(new BigDecimal("0.01")));
            assertThat(o.get("total").decimalValue())
                    .isEqualByComparingTo(o.get("subtotal").decimalValue().add(o.get("delivery_fee").decimalValue()));
        }
    }

    @Test
    void lenientAliasesAndUnknownFields() {
        Actors a = actors();
        ApiResponse dropoff = createOrder(a.customerToken(), key(), """
                {"restaurant_id":"%s","note":"leave at door","dropoff":{"lat":12.98,"lon":77.60},
                 "items":[{"menu_item_id":"m-42","unit_price":99.5},{"menu_item_id":7,"quantity":2}]}"""
                .formatted(a.restaurant()));
        assertThat(dropoff.status()).as(dropoff.raw()).isEqualTo(201);
        JsonNode o = dropoff.body();
        assertThat(o.get("dropoff").get("lat").asDouble()).isEqualTo(12.98);
        assertThat(o.get("dropoff").get("lng").asDouble()).isEqualTo(77.60);
        assertThat(o.get("items").get(0).get("name").asString()).isEqualTo("Item m-42");
        assertThat(o.get("items").get(0).get("menu_item_id").asString()).isEqualTo("m-42");
        assertThat(o.get("items").get(0).get("unit_price").decimalValue()).isEqualByComparingTo("99.50");
        assertThat(o.get("items").get(1).get("menu_item_id").asString()).isEqualTo("7");
        assertThat(o.get("items").get(1).get("qty").asInt()).isEqualTo(2);
        assertThat(o.get("subtotal").decimalValue()).isEqualByComparingTo("499.50");   // 99.50 + 2 × 200.00

        ApiResponse location = createOrder(a.customerToken(), key(), """
                {"restaurant_id":"%s","delivery_location":{"latitude":12.96,"longitude":77.58,"address":"Gate 2"}}"""
                .formatted(a.restaurant()));
        assertThat(location.status()).as(location.raw()).isEqualTo(201);
        assertThat(location.body().get("dropoff").get("lat").asDouble()).isEqualTo(12.96);
        assertThat(location.body().get("dropoff").get("lng").asDouble()).isEqualTo(77.58);
        assertThat(location.body().get("dropoff").get("address").asString()).isEqualTo("Gate 2");

        // no Content-Type header (D11) still works
        ApiResponse noType = request(HttpMethod.POST, "/api/orders", a.customerToken(),
                "{\"restaurant_id\":\"" + a.restaurant() + "\"}", Map.of("Idempotency-Key", key()));
        assertThat(noType.status()).as(noType.raw()).isEqualTo(201);
    }

    @Test
    void invalidBodiesAre400AndCreateNothing() {
        Actors a = actors();
        String r = a.restaurant().toString();
        List<String> bodies = List.of(
                "{}",
                "{\"restaurant_id\":null}",
                "{\"restaurant_id\":\"not-a-uuid\"}",
                "{\"restaurant_id\":\"" + r + "\",\"items\":[{\"qty\":0}]}",
                "{\"restaurant_id\":\"" + r + "\",\"items\":[{\"qty\":51}]}",
                "{\"restaurant_id\":\"" + r + "\",\"items\":[{\"price\":-1}]}",
                "{\"restaurant_id\":\"" + r + "\",\"items\":[null]}",
                "{\"restaurant_id\":\"" + r + "\",\"items\":[{\"qty\":\"many\"}]}",
                "{\"restaurant_id\":\"" + r + "\",\"delivery\":{\"lat\":91,\"lng\":77}}",
                "{\"restaurant_id\":\"" + r + "\",\"delivery\":{\"lat\":12,\"lng\":181}}",
                "{\"restaurant_id\":\"" + r + "\",\"delivery\":{\"lat\":12}}",
                "{\"restaurant_id\":\"" + r + "\",\"items\":[" + "{},".repeat(OrderDtos.MAX_ITEMS) + "{}]}",
                "{\"restaurant_id\":",
                "[]");
        for (String body : bodies) {
            ApiResponse res = createOrder(a.customerToken(), key(), body);
            assertErrorEnvelope(res, 400, "VALIDATION_FAILED");
        }
        assertThat(orderCount(a.customer())).isZero();
    }

    @Test
    void dropoffMoreThan50KmFromTheRestaurantIs400AndCreatesNothing() {
        Actors a = actors();
        // 1° lat ≈ 111.2 km: +0.46° ≈ 51.2 km (rejected), +0.44° ≈ 48.9 km (accepted)
        String far = "{\"restaurant_id\":\"%s\",\"delivery\":{\"lat\":%s,\"lng\":%s}}"
                .formatted(a.restaurant(), R_LAT + 0.46, R_LNG);
        assertThat(Geo.distanceMeters(R_LAT, R_LNG, R_LAT + 0.46, R_LNG)).isBetween(51_000.0, 51_500.0);
        ApiResponse rejected = createOrder(a.customerToken(), key(), far);
        assertErrorEnvelope(rejected, 400, "VALIDATION_FAILED");
        JsonNode fields = rejected.error().get("details").get("fields");
        assertThat(fields).hasSize(1);
        assertThat(fields.get(0).get("field").asString()).isEqualTo("delivery");
        // the alias spelling is rejected the same way
        ApiResponse aliased = createOrder(a.customerToken(), key(),
                "{\"restaurant_id\":\"%s\",\"dropoff\":{\"latitude\":%s,\"longitude\":%s}}"
                        .formatted(a.restaurant(), R_LAT, R_LNG + 0.6));
        assertErrorEnvelope(aliased, 400, "VALIDATION_FAILED");
        assertThat(orderCount(a.customer())).isZero();

        String near = "{\"restaurant_id\":\"%s\",\"delivery\":{\"lat\":%s,\"lng\":%s}}"
                .formatted(a.restaurant(), R_LAT + 0.44, R_LNG);
        assertThat(Geo.distanceMeters(R_LAT, R_LNG, R_LAT + 0.44, R_LNG)).isBetween(48_500.0, 49_000.0);
        ApiResponse accepted = createOrder(a.customerToken(), key(), near);
        assertThat(accepted.status()).as(accepted.raw()).isEqualTo(201);
        assertThat(orderCount(a.customer())).isEqualTo(1);
    }

    @Test
    void orderPlacedPayloadMoneyIsTwoDecimalStringsAndMissingAddressIsNull() {
        Actors a = actors();
        ApiResponse res = createOrder(a.customerToken(), key(), """
                {"restaurant_id":"%s","items":[{"name":"Thali","qty":1,"price":245}],
                 "delivery":{"lat":12.99,"lng":77.59}}""".formatted(a.restaurant()));
        assertThat(res.status()).as(res.raw()).isEqualTo(201);
        UUID id = UUID.fromString(res.body().get("id").asString());

        JsonNode payload = res.body().get("timeline").get(0).get("payload");
        assertThat(payload.get("subtotal").isString()).as(payload.toString()).isTrue();
        assertThat(payload.get("subtotal").asString()).isEqualTo("245.00");
        assertThat(payload.get("delivery_fee").asString()).isEqualTo("42.79");
        assertThat(payload.get("surge_multiplier").asString()).isEqualTo("1.00");
        assertThat(payload.get("total").asString()).isEqualTo("287.79");

        // stored in jsonb as strings, so the exact 2-dp text round-trips
        Map<String, Object> row = jdbc.sql("""
                        SELECT jsonb_typeof(e.payload->'total') AS total_type, e.payload->>'total' AS total_text,
                               e.payload->>'subtotal' AS subtotal_text, e.from_status, o.dropoff_address
                        FROM order_events e JOIN orders o ON o.id = e.order_id
                        WHERE e.order_id = :id AND e.type = 'ORDER_PLACED'""").param("id", id).query().singleRow();
        assertThat(row.get("total_type")).isEqualTo("string");
        assertThat(row.get("total_text")).isEqualTo("287.79");
        assertThat(row.get("subtotal_text")).isEqualTo("245.00");
        assertThat(row.get("from_status")).isNull();
        assertThat(row.get("dropoff_address")).isNull();
        assertThat(res.body().get("dropoff").get("address").isNull()).isTrue();
    }

    @Test
    void missingOrBlankIdempotencyKeyIs400() {
        Actors a = actors();
        String body = "{\"restaurant_id\":\"" + a.restaurant() + "\"}";
        assertErrorEnvelope(createOrder(a.customerToken(), null, body), 400, "IDEMPOTENCY_KEY_MISSING");
        assertErrorEnvelope(createOrder(a.customerToken(), "   ", body), 400, "IDEMPOTENCY_KEY_MISSING");
        assertErrorEnvelope(createOrder(a.customerToken(), "k".repeat(256), body), 400, "VALIDATION_FAILED");
        assertThat(orderCount(a.customer())).isZero();
    }

    @Test
    void unknownRestaurantIs404() {
        Actors a = actors();
        ApiResponse res = createOrder(a.customerToken(), key(), "{\"restaurant_id\":\"" + UUID.randomUUID() + "\"}");
        assertErrorEnvelope(res, 404, "NOT_FOUND");
        assertThat(orderCount(a.customer())).isZero();
    }

    @Test
    void staleCustomerTokenIs403NotA500() {
        Actors a = actors();
        String stale = tokenFor(UUID.randomUUID(), Role.CUSTOMER);   // valid signature, no users row
        assertErrorEnvelope(createOrder(stale, key(), "{\"restaurant_id\":\"" + a.restaurant() + "\"}"), 403,
                "FORBIDDEN");
        // a customer token whose id belongs to a non-customer user is also refused
        String forged = tokenFor(a.rider(), Role.CUSTOMER);
        assertErrorEnvelope(createOrder(forged, key(), "{\"restaurant_id\":\"" + a.restaurant() + "\"}"), 403,
                "FORBIDDEN");
    }

    @Test
    void nonCustomerRolesAre403AndNoTokenIs401() {
        Actors a = actors();
        String body = "{\"restaurant_id\":\"" + a.restaurant() + "\"}";
        assertErrorEnvelope(createOrder(a.restaurantToken(), key(), body), 403, "FORBIDDEN");
        assertErrorEnvelope(createOrder(a.riderToken(), key(), body), 403, "FORBIDDEN");
        assertErrorEnvelope(createOrder(adminToken(), key(), body), 403, "FORBIDDEN");
        assertErrorEnvelope(createOrder(null, key(), body), 401, "UNAUTHENTICATED");
        assertThat(jdbc.sql("SELECT count(*) FROM orders WHERE restaurant_id = :r").param("r", a.restaurant())
                .query(Integer.class).single()).isZero();
    }

    @Test
    void sameKeySameBodyReplays200WithHeaderAndSameOrder() {
        Actors a = actors();
        String key = key();
        ApiResponse first = createOrder(a.customerToken(), key, """
                {"restaurant_id":"%s","items":[{"name":"Dosa","qty":2,"price":120}],"delivery":{"lat":12.98,"lng":77.6}}"""
                .formatted(a.restaurant()));
        assertThat(first.status()).as(first.raw()).isEqualTo(201);
        // same request: other field order, aliases, number formatting, an unknown field
        ApiResponse again = createOrder(a.customerToken(), key, """
                {"x":1,"dropoff":{"lon":77.60,"lat":12.980},"items":[{"unit_price":"120.00","qty":2,"name":"Dosa"}],
                 "restaurant_id":"%s"}""".formatted(a.restaurant()));

        assertThat(again.status()).as(again.raw()).isEqualTo(200);
        assertThat(again.headers().getFirst("Idempotent-Replayed")).isEqualTo("true");
        assertThat(again.body().get("id").asString()).isEqualTo(first.body().get("id").asString());
        assertThat(again.body().get("total").decimalValue()).isEqualByComparingTo(first.body().get("total").decimalValue());
        assertThat(again.body().get("status").asString()).isEqualTo("PLACED");
        UUID id = UUID.fromString(first.body().get("id").asString());
        assertThat(orderCount(a.customer())).isEqualTo(1);
        assertThat(eventCount(id, "ORDER_PLACED")).isEqualTo(1);
        assertThat(eventCount(id, "ORDER_CREATE_REPLAYED")).isEqualTo(1);
        assertThat(again.body().get("timeline")).extracting(e -> e.get("type").asString())
                .containsExactly("ORDER_PLACED", "ORDER_CREATE_REPLAYED");
    }

    @Test
    void replayOfABodyWithoutDropoffReturnsTheOriginalRandomDropoff() {
        Actors a = actors();
        String key = key();
        String body = "{\"restaurant_id\":\"" + a.restaurant() + "\"}";
        ApiResponse first = createOrder(a.customerToken(), key, body);
        ApiResponse second = createOrder(a.customerToken(), key, body);
        assertThat(first.status()).isEqualTo(201);
        assertThat(second.status()).as(second.raw()).isEqualTo(200);
        assertThat(second.body().get("id").asString()).isEqualTo(first.body().get("id").asString());
        assertThat(second.body().get("dropoff")).isEqualTo(first.body().get("dropoff"));
        assertThat(second.body().get("total").decimalValue()).isEqualByComparingTo(first.body().get("total").decimalValue());
    }

    @Test
    void sameKeyDifferentBodyIs422AndChangesNothing() {
        Actors a = actors();
        String key = key();
        ApiResponse first = createOrder(a.customerToken(), key,
                "{\"restaurant_id\":\"" + a.restaurant() + "\",\"items\":[{\"name\":\"Dosa\",\"qty\":1}]}");
        assertThat(first.status()).isEqualTo(201);
        ApiResponse other = createOrder(a.customerToken(), key,
                "{\"restaurant_id\":\"" + a.restaurant() + "\",\"items\":[{\"name\":\"Dosa\",\"qty\":2}]}");
        assertErrorEnvelope(other, 422, "IDEMPOTENCY_KEY_REUSED");
        UUID id = UUID.fromString(first.body().get("id").asString());
        assertThat(orderCount(a.customer())).isEqualTo(1);
        assertThat(eventCount(id, "ORDER_CREATE_REPLAYED")).isZero();
    }

    @Test
    void sameKeyFromAnotherCustomerIsANewOrder() {
        Actors a = actors();
        UUID otherCustomer = insertUser(Role.CUSTOMER);
        String key = key();
        String body = "{\"restaurant_id\":\"" + a.restaurant() + "\"}";
        ApiResponse mine = createOrder(a.customerToken(), key, body);
        ApiResponse theirs = createOrder(tokenFor(otherCustomer, Role.CUSTOMER), key, body);
        assertThat(mine.status()).isEqualTo(201);
        assertThat(theirs.status()).as(theirs.raw()).isEqualTo(201);
        assertThat(theirs.body().get("id").asString()).isNotEqualTo(mine.body().get("id").asString());
        assertThat(theirs.body().get("customer_id").asString()).isEqualTo(otherCustomer.toString());
    }
}
