package com.tomato.live.orders;

import static org.assertj.core.api.Assertions.assertThat;

import com.tomato.live.common.security.Role;
import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

/**
 * The order JSON contract (CLAUDE.md §1: always {@code id}, {@code status}, {@code total}; snake_case
 * everywhere), money as plain 2-dp JSON numbers up to the numeric(10,2) limit, {@code total = subtotal +
 * delivery_fee × surge_multiplier} on the response, the row and the log, and the replay body.
 * Event payload money is compared by value only (number or 2-dp string are both fine).
 */
class OrderContractIT extends OrdersITBase {

    private static final Pattern SNAKE = Pattern.compile("[a-z][a-z0-9]*(_[a-z0-9]+)*");
    /** First "total" in the raw body = the order's top-level total (OrderView writes it before the timeline). */
    private static final Pattern RAW_TOTAL = Pattern.compile("\"total\":([^,}\\]]+)");
    private static final Pattern TWO_DP = Pattern.compile("-?[0-9]+\\.[0-9]{2}");
    private static final List<String> STATUSES =
            List.of("PLACED", "ACCEPTED", "READY", "PICKED_UP", "DELIVERED", "CANCELLED");

    private static String key() {
        return "key-" + UUID.randomUUID();
    }

    private static void assertSnakeCaseKeys(JsonNode node, String path) {
        if (node.isObject()) {
            for (Map.Entry<String, JsonNode> e : node.properties()) {
                assertThat(e.getKey()).as("JSON key at %s", path).matches(SNAKE);
                assertSnakeCaseKeys(e.getValue(), path + "." + e.getKey());
            }
        } else if (node.isArray()) {
            int i = 0;
            for (JsonNode child : node) {
                assertSnakeCaseKeys(child, path + "[" + i++ + "]");
            }
        }
    }

    /** Order JSON: id (UUID string), status (vocabulary word), total (plain JSON number, exactly 2 dp). */
    private static void assertOrderContract(ApiResponse res) {
        JsonNode o = res.body();
        assertThat(o).as(res.raw()).isNotNull();
        assertThat(o.get("id")).as("id: %s", res.raw()).isNotNull();
        assertThat(UUID.fromString(o.get("id").asString())).isNotNull();
        assertThat(o.get("status").isString()).isTrue();
        assertThat(o.get("status").asString()).isIn(STATUSES);
        assertThat(o.get("total")).isNotNull();
        assertThat(o.get("total").isNumber()).as("total is a JSON number: %s", res.raw()).isTrue();
        assertThat(rawTotal(res)).matches(TWO_DP);
        assertThat(new BigDecimal(rawTotal(res))).isEqualByComparingTo(o.get("total").decimalValue());
        assertSnakeCaseKeys(o, "$");
    }

    private static String rawTotal(ApiResponse res) {
        Matcher m = RAW_TOTAL.matcher(res.raw());
        assertThat(m.find()).as("raw total in %s", res.raw()).isTrue();
        return m.group(1);
    }

    @Test
    void everyOrderResponseAndEveryErrorUseTheContractShapeAndSnakeCaseKeys() {
        Actors a = actors();
        Actors other = actors();
        String admin = adminToken();
        String key = key();
        String body = """
                {"restaurantId":"%s","items":[{"menuItemId":"m-1","quantity":2,"unitPrice":99.99}],
                 "deliveryLocation":{"latitude":12.99,"longitude":77.6,"address":"Gate 1"}}""".formatted(a.restaurant());

        ApiResponse created = createOrder(a.customerToken(), key, body);
        assertThat(created.status()).as(created.raw()).isEqualTo(201);
        assertOrderContract(created);
        UUID id = UUID.fromString(created.body().get("id").asString());

        ApiResponse replay = createOrder(a.customerToken(), key, body);
        assertThat(replay.status()).as(replay.raw()).isEqualTo(200);
        assertOrderContract(replay);

        assignRider(id, a.rider());
        for (String token : new String[] {a.customerToken(), a.restaurantToken(), a.riderToken(), admin}) {
            ApiResponse read = get("/api/orders/" + id, token);
            assertThat(read.status()).as(read.raw()).isEqualTo(200);
            assertOrderContract(read);
        }

        markPaid(id);
        for (String to : new String[] {"ACCEPTED", "READY"}) {
            ApiResponse moved = setStatus(id, a.restaurantToken(), to);
            assertThat(moved.status()).as(moved.raw()).isEqualTo(200);
            assertOrderContract(moved);
        }

        // every error body is the envelope, also snake_case
        List<ApiResponse> errors = new ArrayList<>(List.of(
                createOrder(a.customerToken(), key, "{\"restaurant_id\":\"" + a.restaurant() + "\"}"),     // 422
                createOrder(a.customerToken(), null, body),                                                 // 400
                createOrder(a.customerToken(), key(), "{\"restaurant_id\":\"" + UUID.randomUUID() + "\"}"),  // 404
                setStatus(id, a.restaurantToken(), "DELIVERED"),                                           // 409
                setStatus(id, other.customerToken(), "CANCELLED"),                                         // 403
                get("/api/orders/" + id, null)));                                                          // 401
        assertThat(errors).extracting(ApiResponse::status).containsExactly(422, 400, 404, 409, 403, 401);
        for (ApiResponse e : errors) {
            assertThat(e.body()).as(e.raw()).isNotNull();
            assertThat(names(e.body())).containsExactly("error");
            assertSnakeCaseKeys(e.body(), "$");
        }
    }

    @Test
    void wholeRupeeAmountsKeepTwoDecimalsInTheRawJson() {
        Actors a = actors();
        // dropoff = the restaurant itself → fee exactly 25.00; 175.00 + 25.00 = 200.00
        ApiResponse res = createOrder(a.customerToken(), key(), """
                {"restaurant_id":"%s","items":[{"name":"Biryani","qty":1,"price":175}],
                 "delivery":{"lat":12.97,"lng":77.59}}""".formatted(a.restaurant()));
        assertThat(res.status()).as(res.raw()).isEqualTo(201);
        assertThat(rawTotal(res)).isEqualTo("200.00");
        assertThat(res.raw()).contains("\"subtotal\":175.00", "\"delivery_fee\":25.00", "\"surge_multiplier\":1.00");
        ApiResponse read = get("/api/orders/" + res.body().get("id").asString(), a.customerToken());
        assertThat(rawTotal(read)).isEqualTo("200.00");
    }

    @Test
    void moneyUpToTheNumericLimitIsExactAndOneCentMoreIsA400NotA500() {
        Actors a = actors();
        // 19 × 50 × 100000.00 + 49 × 100000.00 + 99974.99 = 99,999,974.99; + fee 25.00 = 99,999,999.99
        StringBuilder items = new StringBuilder();
        for (int i = 0; i < 19; i++) {
            items.append("{\"name\":\"Gold ").append(i).append("\",\"qty\":50,\"price\":100000.00},");
        }
        items.append("{\"name\":\"Gold 19\",\"qty\":49,\"price\":100000.00},");
        String template = "{\"restaurant_id\":\"%s\",\"delivery\":{\"lat\":12.97,\"lng\":77.59},\"items\":[%s%s]}";
        String atLimit = template.formatted(a.restaurant(), items, "{\"name\":\"Last\",\"qty\":1,\"price\":99974.99}");
        String overLimit = template.formatted(a.restaurant(), items, "{\"name\":\"Last\",\"qty\":1,\"price\":99975.00}");

        ApiResponse ok = createOrder(a.customerToken(), key(), atLimit);
        assertThat(ok.status()).as(ok.raw()).isEqualTo(201);
        assertThat(rawTotal(ok)).isEqualTo("99999999.99");   // plain, no exponent
        assertThat(ok.raw()).contains("\"subtotal\":99999974.99");
        UUID id = UUID.fromString(ok.body().get("id").asString());
        assertThat(jdbc.sql("SELECT total FROM orders WHERE id = :id").param("id", id).query(BigDecimal.class)
                .single()).isEqualByComparingTo("99999999.99");

        assertErrorEnvelope(createOrder(a.customerToken(), key(), overLimit), 400, "VALIDATION_FAILED");
        assertThat(orderCount(a.customer())).isEqualTo(1);
    }

    @Test
    void totalIsExactlySubtotalPlusFeeTimesSurgeOnTheResponseTheRowAndTheLog() {
        Actors a = actors();
        String[] itemSets = {
                "[{\"name\":\"A\",\"qty\":3,\"price\":33.33}]",
                "[{\"name\":\"B\",\"qty\":7,\"price\":0.01},{\"name\":\"C\",\"qty\":1,\"price\":0.99}]",
                "[{\"name\":\"D\",\"qty\":3,\"price\":10.005}]",                     // 10.01 each
                "[{\"name\":\"E\",\"qty\":50,\"price\":1234.56}]",
                "[]"};
        for (int i = 0; i < 25; i++) {
            ApiResponse res = createOrder(a.customerToken(), key(),
                    "{\"restaurant_id\":\"" + a.restaurant() + "\",\"items\":" + itemSets[i % itemSets.length] + "}");
            assertThat(res.status()).as(res.raw()).isEqualTo(201);
            JsonNode o = res.body();
            BigDecimal subtotal = o.get("subtotal").decimalValue();
            BigDecimal fee = o.get("delivery_fee").decimalValue();
            BigDecimal surge = o.get("surge_multiplier").decimalValue();
            BigDecimal total = new BigDecimal(rawTotal(res));
            assertThat(total.scale()).isEqualTo(2);
            assertThat(total).as(res.raw()).isEqualByComparingTo(subtotal.add(fee.multiply(surge)));

            BigDecimal sum = BigDecimal.ZERO;
            for (JsonNode item : o.get("items")) {
                sum = sum.add(item.get("unit_price").decimalValue()
                        .multiply(BigDecimal.valueOf(item.get("qty").asInt())));
            }
            assertThat(subtotal).isEqualByComparingTo(sum);

            UUID id = UUID.fromString(o.get("id").asString());
            Map<String, Object> row = jdbc.sql("SELECT subtotal, delivery_fee, surge_multiplier, total FROM orders "
                    + "WHERE id = :id").param("id", id).query().singleRow();
            assertThat((BigDecimal) row.get("subtotal")).isEqualByComparingTo(subtotal);
            assertThat((BigDecimal) row.get("delivery_fee")).isEqualByComparingTo(fee);
            assertThat((BigDecimal) row.get("surge_multiplier")).isEqualByComparingTo(surge);
            assertThat((BigDecimal) row.get("total")).isEqualByComparingTo(total);

            JsonNode placed = o.get("timeline").get(0).get("payload");
            assertThat(money(placed.get("subtotal"))).isEqualByComparingTo(subtotal);
            assertThat(money(placed.get("delivery_fee"))).isEqualByComparingTo(fee);
            assertThat(money(placed.get("surge_multiplier"))).isEqualByComparingTo(surge);
            assertThat(money(placed.get("total"))).isEqualByComparingTo(total);
        }
    }

    @Test
    void eachReplayReturnsTheOriginalOrderPlusExactlyOneReplayEntry() {
        Actors a = actors();
        String key = key();
        ApiResponse original = createOrder(a.customerToken(), key, """
                {"restaurant_id":"%s","items":[{"name":"Dosa","qty":2,"price":120}],
                 "delivery":{"lat":12.98,"lng":77.6,"address":"1 MG Road"}}""".formatted(a.restaurant()));
        assertThat(original.status()).as(original.raw()).isEqualTo(201);
        UUID id = UUID.fromString(original.body().get("id").asString());
        ObjectNode originalWithoutTimeline = (ObjectNode) original.body().deepCopy();
        originalWithoutTimeline.remove("timeline");
        JsonNode originalTimeline = original.body().get("timeline");

        // the same request three times, written differently each time
        String[] variants = {
                "{\"restaurant_id\":\"%s\",\"items\":[{\"name\":\"Dosa\",\"qty\":2,\"price\":120}],"
                        + "\"delivery\":{\"lat\":12.98,\"lng\":77.6,\"address\":\"1 MG Road\"}}",
                "{\"dropoff\":{\"address\":\" 1 MG Road \",\"lon\":77.60,\"lat\":12.980},"
                        + "\"items\":[{\"unit_price\":\"120.00\",\"quantity\":2,\"name\":\"Dosa\"}],\"restaurant_id\":\"%s\"}",
                "{\"restaurant_id\":\"%s\",\"extra\":{\"x\":1},\"items\":[{\"name\":\"Dosa\",\"qty\":2,\"price\":1.2e2}],"
                        + "\"delivery_location\":{\"latitude\":12.98,\"longitude\":77.6,\"address\":\"1 MG Road\"}}"};
        for (int k = 1; k <= variants.length; k++) {
            ApiResponse replay = createOrder(a.customerToken(), key, variants[k - 1].formatted(a.restaurant()));
            assertThat(replay.status()).as("replay %d: %s", k, replay.raw()).isEqualTo(200);
            assertThat(replay.headers().getFirst("Idempotent-Replayed")).isEqualTo("true");
            assertThat(replay.headers().getLocation()).isNull();

            ObjectNode withoutTimeline = (ObjectNode) replay.body().deepCopy();
            withoutTimeline.remove("timeline");
            assertThat((JsonNode) withoutTimeline).as("replay %d equals the original (updated_at included)", k)
                    .isEqualTo(originalWithoutTimeline);

            JsonNode timeline = replay.body().get("timeline");
            assertThat(timeline.size()).isEqualTo(originalTimeline.size() + k);
            for (int i = 0; i < originalTimeline.size(); i++) {
                assertThat(timeline.get(i)).isEqualTo(originalTimeline.get(i));
            }
            JsonNode last = timeline.get(timeline.size() - 1);
            assertThat(last.get("type").asString()).isEqualTo("ORDER_CREATE_REPLAYED");
            assertThat(last.get("actor_role").asString()).isEqualTo("CUSTOMER");
            assertThat(last.get("from_status").isNull()).isTrue();
            assertThat(last.get("to_status").isNull()).isTrue();
            assertThat(last.get("payload").get("idempotency_key").asString()).isEqualTo(key);
            assertThat(eventCount(id, "ORDER_CREATE_REPLAYED")).isEqualTo(k);
        }
        assertThat(eventCount(id, "ORDER_PLACED")).isEqualTo(1);
        assertThat(jdbc.sql("SELECT count(*) FROM order_events WHERE order_id = :id AND actor_id = :c "
                        + "AND actor_role = 'CUSTOMER'").param("id", id).param("c", a.customer())
                .query(Integer.class).single()).as("every create/replay event names the customer").isEqualTo(4);
        assertThat(orderCount(a.customer())).isEqualTo(1);

        // documented decision: a replay after the order moved on still returns 200 with the CURRENT order
        assertThat(setStatus(id, a.customerToken(), "CANCELLED").status()).isEqualTo(200);
        ApiResponse late = createOrder(a.customerToken(), key, variants[0].formatted(a.restaurant()));
        assertThat(late.status()).as(late.raw()).isEqualTo(200);
        assertThat(late.body().get("id").asString()).isEqualTo(id.toString());
        assertThat(late.body().get("status").asString()).isEqualTo("CANCELLED");
        assertThat(orderCount(a.customer())).isEqualTo(1);
    }

    @Test
    void idempotencyKeyOf255CharactersIsAcceptedAndReplays() {
        Actors a = actors();
        String key = "k".repeat(254) + "x";
        String body = "{\"restaurant_id\":\"" + a.restaurant() + "\"}";
        ApiResponse first = createOrder(a.customerToken(), key, body);
        assertThat(first.status()).as(first.raw()).isEqualTo(201);
        ApiResponse again = createOrder(a.customerToken(), key, body);
        assertThat(again.status()).as(again.raw()).isEqualTo(200);
        assertThat(again.body().get("id")).isEqualTo(first.body().get("id"));
        assertThat(jdbc.sql("SELECT idempotency_key FROM orders WHERE customer_id = :c").param("c", a.customer())
                .query(String.class).single()).isEqualTo(key);
        // 256 characters is refused
        assertErrorEnvelope(createOrder(a.customerToken(), key + "y", body), 400, "VALIDATION_FAILED");
        // another role presenting the same key cannot create or replay
        assertErrorEnvelope(createOrder(tokenFor(a.restaurant(), Role.RESTAURANT), key, body), 403, "FORBIDDEN");
        assertThat(orderCount(a.customer())).isEqualTo(1);
    }
}
