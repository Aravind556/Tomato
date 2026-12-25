package com.tomato.live.dispatch;

import static org.assertj.core.api.Assertions.assertThat;

import com.tomato.live.common.geo.GeoCell;
import com.tomato.live.dispatch.service.SurgeService;
import java.math.BigDecimal;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import org.awaitility.Awaitility;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.context.TestPropertySource;
import tools.jackson.databind.JsonNode;

/**
 * Surge pricing and order batching end to end, with the dispatch workers running. The surge monitor's interval is one
 * hour, so the hot cells change only when a test calls {@code refresh()}.
 */
@TestPropertySource(properties = {
        "app.surge.enabled=true", "app.surge.interval=1h", "app.batching.enabled=true",
        "app.dispatch.retry-delay=1s"
})
class SurgeAndBatchingIT extends DispatchITBase {

    @Autowired
    SurgeService surge;

    private ApiResponse create(Shop shop, City dropoff) {
        ApiResponse res = createOrder(shop.customerToken(), "key-" + UUID.randomUUID(),
                "{\"restaurant_id\":\"" + shop.restaurant() + "\",\"delivery\":{\"lat\":" + dropoff.lat()
                        + ",\"lng\":" + dropoff.lng() + "}}");
        assertThat(res.status()).as(res.raw()).isEqualTo(201);
        track(UUID.fromString(res.body().get("id").asString()));
        return res;
    }

    private UUID readyOrderTo(Shop shop, City dropoff) {
        UUID order = UUID.fromString(create(shop, dropoff).body().get("id").asString());
        markPaid(order);
        assertThat(setStatus(order, shop.restaurantToken(), "ACCEPTED").status()).isEqualTo(200);
        assertThat(setStatus(order, shop.restaurantToken(), "READY").status()).isEqualTo(200);
        return order;
    }

    // ---------------------------------------------------------------- batching

    @Test
    void aSecondOrderOnTheSameRouteGoesToTheRiderAlreadyCarryingOne() {
        City city = newCity();
        Shop shop = newShop(city);
        UUID carrying = pingedRider(2, city, 400);
        UUID first = readyOrderTo(shop, city.offset(3_000, 0));
        assertThat(accept(carrying, awaitOfferId(carrying, first)).status()).isEqualTo(200);
        UUID closer = pingedRider(2, city, 100);

        UUID second = readyOrderTo(shop, city.offset(3_300, 200));

        JsonNode offer = awaitOffer(carrying, second);
        assertThat(offer.get("batched").asBoolean()).isTrue();
        assertThat(offer.get("batch_with").asString()).isEqualTo(first.toString());
        assertThat(payloads(second, "OFFER_CREATED").getFirst().get("batch_with").asString())
                .isEqualTo(first.toString());

        ApiResponse accepted = accept(carrying, UUID.fromString(offer.get("offer_id").asString()));
        assertThat(accepted.status()).as(accepted.raw()).isEqualTo(200);
        assertThat(accepted.body().get("batch_with").asString()).isEqualTo(first.toString());
        JsonNode order = get("/api/orders/" + second, shop.customerToken()).body();
        assertThat(order.get("batched").asBoolean()).isTrue();
        assertThat(order.get("batch_with").asString()).isEqualTo(first.toString());
        assertThat(get("/api/orders/" + first, shop.customerToken()).body().get("batched").asBoolean()).isFalse();
        assertThat(activeLoad(carrying)).isEqualTo(2);
        assertDispatchInvariants(List.of(carrying, closer));
    }

    @Test
    void anOrderInTheOppositeDirectionGoesToTheNearestRider() {
        City city = newCity();
        Shop shop = newShop(city);
        UUID carrying = pingedRider(2, city, 400);
        UUID first = readyOrderTo(shop, city.offset(3_000, 0));
        assertThat(accept(carrying, awaitOfferId(carrying, first)).status()).isEqualTo(200);
        UUID closer = pingedRider(2, city, 100);

        UUID second = readyOrderTo(shop, city.offset(-3_000, 0));

        JsonNode offer = awaitOffer(closer, second);
        assertThat(offer.get("batched").asBoolean()).isFalse();
        assertThat(offer.get("batch_with").isNull()).isTrue();
    }

    /**
     * The batching bonus is 1500 m, so a rider 1900 m farther away than the nearest one loses, except in a hot cell,
     * where the bonus doubles. {@code hot}: made hot by 4 waiting orders before any rider is around.
     */
    private void batchingRiderFarBehindTheNearestOne(boolean hot) {
        City city = newCity();
        Shop shop = newShop(city);
        if (hot) {
            List<UUID> waiting = new ArrayList<>();
            for (int i = 0; i < 4; i++) {
                waiting.add(readyOrderTo(shop, city.offset(2_000, 0)));
            }
            surge.refresh();
            String admin = adminToken();
            waiting.forEach(o -> assertThat(setStatus(o, admin, "CANCELLED", "demand gone").status()).isEqualTo(200));
        }
        assertThat(surge.isHot(city.lat(), city.lng())).isEqualTo(hot);
        UUID carrying = pingedRider(2, city, 2_000);
        UUID first = readyOrderTo(shop, city.offset(3_000, 0));
        assertThat(accept(carrying, awaitOfferId(carrying, first)).status()).isEqualTo(200);
        UUID closer = pingedRider(2, city, 100);

        UUID second = readyOrderTo(shop, city.offset(3_300, 200));

        assertThat(awaitOffer(hot ? carrying : closer, second).get("batched").asBoolean()).isEqualTo(hot);
        assertDispatchInvariants(List.of(carrying, closer));
    }

    @Test
    void theBatchingBonusDoesNotOutweighAMuchNearerRider() {
        batchingRiderFarBehindTheNearestOne(false);
    }

    @Test
    void inAHotCellTheBatchingBonusDoubles() {
        batchingRiderFarBehindTheNearestOne(true);
    }

    @Test
    void anOrderAcceptedAfterTheCarriedOneWasDeliveredIsNotBatched() {
        City city = newCity();
        Shop shop = newShop(city);
        UUID rider = pingedRider(2, city, 400);
        UUID first = readyOrderTo(shop, city.offset(3_000, 0));
        assertThat(accept(rider, awaitOfferId(rider, first)).status()).isEqualTo(200);
        UUID second = readyOrderTo(shop, city.offset(3_300, 200));
        JsonNode offer = awaitOffer(rider, second);
        assertThat(offer.get("batched").asBoolean()).isTrue();

        for (String status : List.of("PICKED_UP", "DELIVERED")) {
            assertThat(setStatus(first, riderToken(rider), status).status()).isEqualTo(200);
        }
        assertThat(accept(rider, UUID.fromString(offer.get("offer_id").asString())).status()).isEqualTo(200);

        JsonNode order = get("/api/orders/" + second, shop.customerToken()).body();
        assertThat(order.get("batched").asBoolean()).isFalse();
        assertThat(order.get("batch_with").isNull()).isTrue();
    }

    // ---------------------------------------------------------------- surge

    @Test
    void anOfferedOrderIsNoDemandAndAFullRiderIsNoSupply() {
        City city = newCity();
        Shop shop = newShop(city);
        UUID rider = pingedRider(3, city, 100);
        for (int i = 0; i < 3; i++) {
            readyOrderTo(shop, city.offset(2_000, 0));
        }
        Awaitility.await().atMost(OFFER_WAIT).until(() -> offers(rider).size() == 3); // no free slot left
        surge.refresh();
        assertThat(surge.isHot(city.lat(), city.lng())).as("all three orders are being offered").isFalse();

        for (int i = 0; i < 3; i++) {
            readyOrderTo(shop, city.offset(2_000, 0));
        }
        surge.refresh();
        assertThat(surge.hotCells()).filteredOn(h -> h.cell().equals(GeoCell.of(city.lat(), city.lng())))
                .singleElement().satisfies(h -> {
                    assertThat(h.waitingOrders()).isEqualTo(3);
                    assertThat(h.availableRiders()).isZero();
                });
    }

    @Test
    void aBusyAreaRaisesTheDeliveryFeeOfNewOrdersOnly() {
        City city = newCity();
        Shop shop = newShop(city);
        List<UUID> waiting = new ArrayList<>();
        for (int i = 0; i < 4; i++) {
            waiting.add(readyOrderTo(shop, city.offset(2_000, 0)));
        }
        assertThat(create(shop, city.offset(2_000, 0)).body().get("surge_multiplier").decimalValue())
                .as("before the refresh").isEqualByComparingTo("1.00");

        surge.refresh();

        JsonNode surged = create(shop, city.offset(2_000, 0)).body();
        assertThat(surged.get("surge_multiplier").decimalValue()).isEqualByComparingTo("1.50");
        BigDecimal total = surged.get("total").decimalValue();
        assertThat(total).isCloseTo(surged.get("subtotal").decimalValue()
                        .add(surged.get("delivery_fee").decimalValue().multiply(new BigDecimal("1.50"))),
                org.assertj.core.api.Assertions.within(new BigDecimal("0.01")));

        JsonNode view = get("/api/admin/surge", adminToken()).body();
        assertThat(names(view)).containsExactlyInAnyOrder("enabled", "computed_at", "cells");
        String cell = GeoCell.of(city.lat(), city.lng()).geohash();
        assertThat(view.get("cells")).anySatisfy(c -> {
            assertThat(c.get("cell").asString()).isEqualTo(cell);
            assertThat(c.get("waiting_orders").asInt()).isEqualTo(4);
            assertThat(c.get("available_riders").asInt()).isZero();
            assertThat(c.get("multiplier").decimalValue()).isEqualByComparingTo("1.50");
        });

        String admin = adminToken();
        waiting.forEach(o -> setStatus(o, admin, "CANCELLED", "demand gone"));
        surge.refresh();
        assertThat(create(shop, city.offset(2_000, 0)).body().get("surge_multiplier").decimalValue())
                .isEqualByComparingTo("1.00");
        assertThat(get("/api/orders/" + surged.get("id").asString(), shop.customerToken()).body().get("total")
                .decimalValue()).as("the price of an existing order never changes").isEqualByComparingTo(total);
    }

    @Test
    void enoughFreeRidersNearbyMeansNoSurge() {
        City city = newCity();
        Shop shop = newShop(city);
        for (int i = 0; i < 4; i++) {
            pingedRider(2, city, 100 + i);
        }
        for (int i = 0; i < 4; i++) {
            readyOrderTo(shop, city.offset(2_000, 0));
        }
        surge.refresh();
        assertThat(surge.multiplierAt(city.lat(), city.lng())).isEqualByComparingTo("1.00");
    }

    @Test
    void inAHotCellDispatchAlsoReachesRidersBeyondTheNormalRadius() {
        City city = newCity();
        Shop shop = newShop(city);
        UUID farRider = pingedRider(1, city, 10_000);
        List<UUID> waiting = new ArrayList<>();
        for (int i = 0; i < 3; i++) {
            waiting.add(readyOrderTo(shop, city.offset(2_000, 0)));
        }
        // each order had a full round without finding anyone within 8 km
        Awaitility.await().atMost(OFFER_WAIT).until(() -> waiting.stream().allMatch(o -> dispatchAttempt(o) >= 1));
        assertThat(offers(farRider)).isEmpty();

        surge.refresh();

        Awaitility.await().atMost(Duration.ofSeconds(10)).until(() -> !offers(farRider).isEmpty());
        assertThat(offers(farRider).getFirst().get("distance_m").asInt()).isBetween(9_900, 10_100);
    }
}
