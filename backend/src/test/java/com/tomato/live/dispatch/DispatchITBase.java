package com.tomato.live.dispatch;

import static org.assertj.core.api.Assertions.assertThat;

import com.tomato.live.common.security.Role;
import com.tomato.live.dispatch.service.DispatchMaintenance;
import com.tomato.live.dispatch.service.DispatchMetrics;
import com.tomato.live.orders.OrdersITBase;
import com.tomato.live.riders.repository.LocationStore;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import org.awaitility.Awaitility;
import org.junit.jupiter.api.AfterEach;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.redis.core.RedisCallback;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.TestPropertySource;
import tools.jackson.databind.JsonNode;

/**
 * Base of the dispatch ITs: the dispatch workers run in this context ({@code app.dispatch.enabled=true}), which is
 * closed after each class so other components' ITs never see dispatch activity.
 * <p>
 * Isolation on the shared database / Redis: every test works in its own random "city" far away from the
 * other fixtures (12.97, 77.59) and from other tests, so a dispatch round only ever finds the riders that test placed
 * there. Orders a test created and left waiting are cancelled after it (which also releases their offers).
 */
@TestPropertySource(properties = "app.dispatch.enabled=true")
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
public abstract class DispatchITBase extends OrdersITBase {

    protected static final Duration OFFER_WAIT = Duration.ofSeconds(5);

    @Autowired
    protected LocationStore locations;

    @Autowired
    protected DispatchMetrics dispatchMetrics;

    @Autowired
    protected DispatchMaintenance maintenance;

    /** Synchronized: load-shaped tests create orders from several threads. */
    private final List<UUID> createdOrders = Collections.synchronizedList(new ArrayList<>());

    /** A point; {@link #offset} moves it by metres (small distances, flat-earth approximation). */
    protected record City(double lat, double lng) {

        City offset(double northM, double eastM) {
            double dLat = northM / 111_320.0;
            double dLng = eastM / (111_320.0 * Math.cos(Math.toRadians(lat)));
            return new City(lat + dLat, lng + dLng);
        }
    }

    /** A restaurant and a customer in a city, with tokens. */
    protected record Shop(City city, UUID restaurant, String restaurantToken, UUID customer, String customerToken) {
    }

    /** A random city far from every other fixture (lat ±50, lng -170..-20; the default fixtures are at 77.59 E). */
    protected City newCity() {
        ThreadLocalRandom r = ThreadLocalRandom.current();
        return new City(r.nextDouble(-50, 50), r.nextDouble(-170, -20));
    }

    protected Shop newShop(City city) {
        UUID restaurant = insertUser(Role.RESTAURANT);
        jdbc.sql("""
                        INSERT INTO restaurants (id, user_id, name, lat, lng, prep_minutes)
                        VALUES (:id, :id, 'Dispatch Test Restaurant', :lat, :lng, 15)
                        """)
                .param("id", restaurant).param("lat", city.lat()).param("lng", city.lng()).update();
        UUID customer = insertUser(Role.CUSTOMER);
        return new Shop(city, restaurant, tokenFor(restaurant, Role.RESTAURANT), customer,
                tokenFor(customer, Role.CUSTOMER));
    }

    // ---------------------------------------------------------------- riders

    /** A rider that has really pinged (D19: {@code ts} present) at {@code northM} metres north of the city. */
    protected UUID pingedRider(int capacity, City city, double northM) {
        UUID rider = insertRider(capacity);
        ping(rider, city.offset(northM, 0));
        return rider;
    }

    protected void ping(UUID rider, City at) {
        ApiResponse res = post("/api/riders/" + rider + "/location", tokenFor(rider, Role.RIDER),
                "{\"lat\":" + at.lat() + ",\"lng\":" + at.lng() + "}");
        assertThat(res.status()).as("ping: %s", res.raw()).isBetween(200, 299);
    }

    /** A rider placed the way the eval seed places it: GEO position and liveness, but it never pinged (no ts). */
    protected UUID unpingedRider(int capacity, City city, double northM) {
        UUID rider = insertRider(capacity);
        City at = city.offset(northM, 0);
        locations.seed(List.of(new LocationStore.Seed(rider, at.lat(), at.lng())), redisNowMs(), 500);
        return rider;
    }

    protected long redisNowMs() {
        return redis.execute((RedisCallback<Long>) c -> c.serverCommands().time(TimeUnit.MILLISECONDS));
    }

    protected String riderToken(UUID rider) {
        return tokenFor(rider, Role.RIDER);
    }

    protected int pendingOffers(UUID rider) {
        return jdbc.sql("SELECT pending_offers FROM riders WHERE id = :id").param("id", rider)
                .query(Integer.class).single();
    }

    protected int activeLoad(UUID rider) {
        return jdbc.sql("SELECT active_load FROM riders WHERE id = :id").param("id", rider)
                .query(Integer.class).single();
    }

    // ---------------------------------------------------------------- orders

    /** Places an order at the shop, pays it (fixture), and moves it ACCEPTED → READY through the API. */
    protected UUID readyOrder(Shop shop) {
        UUID order = placedPaidAccepted(shop);
        ApiResponse ready = setStatus(order, shop.restaurantToken(), "READY");
        assertThat(ready.status()).as(ready.raw()).isEqualTo(200);
        return order;
    }

    /** PLACED → paid → ACCEPTED (not READY yet: nothing is dispatched). */
    protected UUID placedPaidAccepted(Shop shop) {
        ApiResponse res = createOrder(shop.customerToken(), "key-" + UUID.randomUUID(),
                "{\"restaurant_id\":\"" + shop.restaurant() + "\"}");
        assertThat(res.status()).as(res.raw()).isEqualTo(201);
        UUID order = UUID.fromString(res.body().get("id").asString());
        createdOrders.add(order);
        markPaid(order);
        ApiResponse accepted = setStatus(order, shop.restaurantToken(), "ACCEPTED");
        assertThat(accepted.status()).as(accepted.raw()).isEqualTo(200);
        return order;
    }

    protected void track(UUID order) {
        createdOrders.add(order);
    }

    protected UUID orderRider(UUID order) {
        return jdbc.sql("SELECT rider_id FROM orders WHERE id = :id").param("id", order).query(UUID.class)
                .optional().orElse(null);
    }

    protected int dispatchAttempt(UUID order) {
        return jdbc.sql("SELECT dispatch_attempt FROM orders WHERE id = :id").param("id", order)
                .query(Integer.class).single();
    }

    // ---------------------------------------------------------------- offers

    protected List<JsonNode> offers(UUID rider) {
        ApiResponse res = get("/api/riders/" + rider + "/offers", riderToken(rider));
        assertThat(res.status()).as(res.raw()).isEqualTo(200);
        assertThat(names(res.body())).as("frozen shape {\"offers\":[...]}").containsExactly("offers");
        assertThat(res.body().get("offers").isArray()).isTrue();
        List<JsonNode> list = new ArrayList<>();
        res.body().get("offers").forEach(list::add);
        return list;
    }

    /** Waits until the rider has a live offer for {@code order} and returns it. */
    protected JsonNode awaitOffer(UUID rider, UUID order) {
        JsonNode[] found = new JsonNode[1];
        Awaitility.await().atMost(OFFER_WAIT).pollInterval(Duration.ofMillis(50)).until(() -> {
            for (JsonNode o : offers(rider)) {
                if (order.toString().equals(o.get("order_id").asString())) {
                    found[0] = o;
                    return true;
                }
            }
            return false;
        });
        return found[0];
    }

    protected UUID awaitOfferId(UUID rider, UUID order) {
        return UUID.fromString(awaitOffer(rider, order).get("offer_id").asString());
    }

    protected ApiResponse accept(UUID rider, UUID offer) {
        return post("/api/riders/" + rider + "/offers/" + offer + "/accept", riderToken(rider), null);
    }

    protected ApiResponse decline(UUID rider, UUID offer) {
        return post("/api/riders/" + rider + "/offers/" + offer + "/decline", riderToken(rider), null);
    }

    protected String offerStatus(UUID offer) {
        return jdbc.sql("SELECT status FROM offers WHERE id = :id").param("id", offer).query(String.class).single();
    }

    /** Offers of an order to a rider (any status). */
    protected int offerCount(UUID order, UUID rider) {
        return jdbc.sql("SELECT count(*) FROM offers WHERE order_id = :o AND rider_id = :r")
                .param("o", order).param("r", rider).query(Integer.class).single();
    }

    /** Makes the order's PENDING offer due for the sweeper (expires_at in the past, DB clock). */
    protected void expireNow(UUID offer) {
        assertThat(jdbc.sql("""
                        UPDATE offers SET expires_at = now() - interval '1 second'
                         WHERE id = :id AND status = 'PENDING'""")
                .param("id", offer).update()).isEqualTo(1);
    }

    // ---------------------------------------------------------------- events

    protected List<String> eventTypes(UUID order) {
        return jdbc.sql("SELECT type FROM order_events WHERE order_id = :id ORDER BY at, seq").param("id", order)
                .query(String.class).list();
    }

    /** Payloads (as JSON) of the order's events of {@code type}, oldest first. */
    protected List<JsonNode> payloads(UUID order, String type) {
        return jdbc.sql("SELECT payload::text FROM order_events WHERE order_id = :id AND type = :t ORDER BY at, seq")
                .param("id", order).param("t", type).query(String.class).list().stream()
                .map(jsonMapper::readTree).toList();
    }

    // ---------------------------------------------------------------- invariants

    /**
     * The step-5 SQL invariants over the given riders and the whole offers table: never two ACCEPTED offers for an
     * order, never an order whose rider differs from its ACCEPTED offer's rider, no rider over capacity or with a
     * negative counter, and each rider's counters equal what the offers and orders say ({@code pending_offers} =
     * its PENDING offers, {@code active_load} = its ACCEPTED offers whose order is READY / PICKED_UP).
     */
    protected void assertDispatchInvariants(List<UUID> riders) {
        assertThat(invariantViolations(riders)).as("dispatch invariants (one snapshot)").isEmpty();
        assertThat(jdbc.sql("""
                SELECT count(*) FROM (SELECT order_id FROM offers WHERE status = 'ACCEPTED'
                                       GROUP BY order_id HAVING count(*) > 1) x""")
                .query(Long.class).single()).as("orders with more than one ACCEPTED offer").isZero();
        assertThat(jdbc.sql("""
                SELECT count(*) FROM orders o JOIN offers f ON f.order_id = o.id AND f.status = 'ACCEPTED'
                 WHERE o.rider_id IS DISTINCT FROM f.rider_id AND o.status IN ('READY', 'PICKED_UP', 'DELIVERED')""")
                .query(Long.class).single()).as("orders whose rider differs from the accepted offer").isZero();
        String ids = "{" + String.join(",", riders.stream().map(UUID::toString).toList()) + "}";
        List<Map<String, Object>> rows = jdbc.sql("""
                        SELECT r.id, r.capacity, r.active_load, r.pending_offers,
                               (SELECT count(*) FROM offers f WHERE f.rider_id = r.id AND f.status = 'PENDING')
                                   AS pending_real,
                               (SELECT count(*) FROM offers f JOIN orders o ON o.id = f.order_id
                                 WHERE f.rider_id = r.id AND f.status = 'ACCEPTED'
                                   AND o.status IN ('READY', 'PICKED_UP')) AS active_real
                          FROM riders r WHERE r.id = ANY(CAST(:ids AS uuid[]))""")
                .param("ids", ids).query().listOfRows();
        assertThat(rows).hasSize(riders.size());
        for (Map<String, Object> r : rows) {
            int capacity = ((Number) r.get("capacity")).intValue();
            int active = ((Number) r.get("active_load")).intValue();
            int pending = ((Number) r.get("pending_offers")).intValue();
            assertThat(active).as("active_load >= 0, rider %s", r.get("id")).isGreaterThanOrEqualTo(0);
            assertThat(pending).as("pending_offers >= 0, rider %s", r.get("id")).isGreaterThanOrEqualTo(0);
            assertThat(active + pending).as("capacity, rider %s", r.get("id")).isLessThanOrEqualTo(capacity);
            assertThat(pending).as("pending_offers = PENDING offers, rider %s", r.get("id"))
                    .isEqualTo(((Number) r.get("pending_real")).intValue());
            assertThat(active).as("active_load = accepted live orders, rider %s", r.get("id"))
                    .isEqualTo(((Number) r.get("active_real")).intValue());
        }
    }

    /**
     * Every dispatch invariant in ONE statement, so all counts come from one snapshot and the check is valid while
     * dispatch is running (every write that moves a counter changes the offer / order rows in the same transaction).
     * Global: no order with two ACCEPTED or two PENDING offers, no order whose {@code rider_id} differs from its
     * ACCEPTED offer's rider, no PENDING offer on an order that is not READY or already has a rider. For
     * {@code riders}: no counter negative or over capacity, {@code pending_offers} = its PENDING offers,
     * {@code active_load} = its ACCEPTED offers of READY / PICKED_UP orders, and every order assigned to it has an
     * ACCEPTED offer by it. Returns one line per violation (empty = all good).
     */
    protected List<String> invariantViolations(List<UUID> riders) {
        return jdbc.sql("""
                        SELECT 'two ACCEPTED offers: order ' || order_id FROM offers WHERE status = 'ACCEPTED'
                         GROUP BY order_id HAVING count(*) > 1
                        UNION ALL
                        SELECT 'two PENDING offers: order ' || order_id FROM offers WHERE status = 'PENDING'
                         GROUP BY order_id HAVING count(*) > 1
                        UNION ALL
                        SELECT 'rider differs from the ACCEPTED offer: order ' || o.id
                          FROM orders o JOIN offers f ON f.order_id = o.id AND f.status = 'ACCEPTED'
                         WHERE o.rider_id IS DISTINCT FROM f.rider_id
                        UNION ALL
                        SELECT 'PENDING offer on an unavailable order: order ' || o.id || ' status=' || o.status
                          FROM orders o JOIN offers f ON f.order_id = o.id AND f.status = 'PENDING'
                         WHERE o.status <> 'READY' OR o.rider_id IS NOT NULL
                        UNION ALL
                        SELECT 'assigned without an ACCEPTED offer: order ' || o.id
                          FROM orders o
                         WHERE o.rider_id = ANY(CAST(:ids AS uuid[]))
                           AND NOT EXISTS (SELECT 1 FROM offers f WHERE f.order_id = o.id AND f.rider_id = o.rider_id
                                                                    AND f.status = 'ACCEPTED')
                        UNION ALL
                        SELECT 'counters: rider ' || r.id || ' capacity=' || r.capacity || ' active=' || r.active_load
                               || ' pending=' || r.pending_offers || ' pending_real=' || p.n || ' active_real=' || a.n
                          FROM riders r
                          CROSS JOIN LATERAL (SELECT count(*) AS n FROM offers f
                                               WHERE f.rider_id = r.id AND f.status = 'PENDING') p
                          CROSS JOIN LATERAL (SELECT count(*) AS n FROM offers f JOIN orders o ON o.id = f.order_id
                                               WHERE f.rider_id = r.id AND f.status = 'ACCEPTED'
                                                 AND o.status IN ('READY', 'PICKED_UP')) a
                         WHERE r.id = ANY(CAST(:ids AS uuid[]))
                           AND (r.active_load < 0 OR r.pending_offers < 0
                                OR r.active_load + r.pending_offers > r.capacity
                                OR r.pending_offers <> p.n OR r.active_load <> a.n)""")
                .param("ids", uuidArray(riders)).query(String.class).list();
    }

    protected static String uuidArray(List<UUID> ids) {
        return "{" + String.join(",", ids.stream().map(UUID::toString).toList()) + "}";
    }

    /** {@code GET /api/admin/invariants} must report 0/0 in exactly its frozen shape. */
    protected void assertAdminInvariantsZero() {
        ApiResponse res = get("/api/admin/invariants", adminToken());
        assertThat(res.status()).as(res.raw()).isEqualTo(200);
        assertThat(names(res.body())).containsExactlyInAnyOrder("double_assigned_orders", "riders_over_capacity");
        assertThat(res.body().get("double_assigned_orders").asLong()).as(res.raw()).isZero();
        assertThat(res.body().get("riders_over_capacity").asLong()).as(res.raw()).isZero();
    }

    // ---------------------------------------------------------------- deterministic interleavings

    /**
     * Takes {@code FOR NO KEY UPDATE} on the rider rows in {@code lock} (a {@link #lockConnection()}, outside the app
     * pool). It blocks exactly what races on the rider's counters (reservation, accept, the expiry sweeper's
     * {@code lockReservations}) but not the FK checks of offer inserts ({@code FOR KEY SHARE}), so a dispatch round can
     * be parked right at its conditional reservation.
     */
    protected static void lockRiderRows(Connection lock, UUID... riders) throws SQLException {
        for (UUID r : riders) {
            try (PreparedStatement ps = lock.prepareStatement("SELECT id FROM riders WHERE id = ? FOR NO KEY UPDATE")) {
                ps.setObject(1, r);
                ps.executeQuery().close();
            }
        }
    }

    protected static int execute(Connection c, String sql, Object... params) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement(sql)) {
            for (int i = 0; i < params.length; i++) {
                ps.setObject(i + 1, params[i]);
            }
            return ps.executeUpdate();
        }
    }

    /** The text of the conditional reservation ({@code RiderRepository.reserveOffer}) as seen in pg_stat_activity. */
    protected static final String RESERVE_SQL = "pending_offers = pending_offers + 1";
    /** The expiry sweeper's rider lock ({@code RiderRepository.lockReservations}). */
    protected static final String SWEEPER_RIDER_LOCK_SQL = "pending_offers AS \"pendingOffers\" FROM riders";

    // ---------------------------------------------------------------- cleanup

    /** Cancels the orders this test left waiting (admin may cancel PLACED / ACCEPTED / READY), releasing offers. */
    @AfterEach
    void cancelLeftovers() {
        if (createdOrders.isEmpty()) {
            return;
        }
        String admin = adminToken();
        for (UUID order : createdOrders) {
            String status = jdbc.sql("SELECT status FROM orders WHERE id = :id").param("id", order)
                    .query(String.class).optional().orElse("GONE");
            if (status.equals("PLACED") || status.equals("ACCEPTED") || status.equals("READY")) {
                setStatus(order, admin, "CANCELLED", "test cleanup");
            }
        }
        createdOrders.clear();
    }
}
