package com.tomato.live.common.db;

import static org.assertj.core.api.Assertions.assertThat;

import com.tomato.live.restaurants.entity.Restaurant;
import com.tomato.live.restaurants.repository.RestaurantRepository;
import com.tomato.live.riders.entity.Rider;
import com.tomato.live.riders.repository.RiderRepository;
import com.tomato.live.auth.entity.User;
import com.tomato.live.auth.repository.UserRepository;
import com.tomato.live.common.security.Role;
import com.tomato.live.dispatch.entity.Offer;
import com.tomato.live.dispatch.entity.OfferStatus;
import com.tomato.live.orders.entity.Order;
import com.tomato.live.events.entity.OrderEvent;
import com.tomato.live.events.entity.OrderEventType;
import com.tomato.live.orders.entity.OrderStatus;
import com.tomato.live.orders.entity.PaymentStatus;
import com.tomato.live.payments.entity.PaymentEvent;
import com.tomato.live.testsupport.IntegrationTestBase;
import jakarta.persistence.EntityManager;
import jakarta.persistence.EntityManagerFactory;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.hibernate.engine.spi.SessionFactoryImplementor;
import org.hibernate.metamodel.mapping.EntityMappingType;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * schema.sql owns the tables and Hibernate runs with ddl-auto=none, so nothing else checks that the
 * entities match it. This test does: every entity maps exactly the table's columns (no missing, no
 * extra), and every entity round-trips through Hibernate (enum text, jsonb, numeric, timestamptz, DB
 * defaults for read-only columns, identity rule id = user_id).
 */
class EntityMappingIT extends IntegrationTestBase {

    private static final Map<Class<?>, String> TABLES = Map.of(
            User.class, "users",
            Restaurant.class, "restaurants",
            Rider.class, "riders",
            Order.class, "orders",
            OrderEvent.class, "order_events",
            Offer.class, "offers",
            PaymentEvent.class, "payment_events");

    @Autowired
    EntityManagerFactory emf;

    @Autowired
    EntityManager em;

    @Autowired
    PlatformTransactionManager transactionManager;

    @Autowired
    UserRepository users;

    @Autowired
    RiderRepository riders;

    @Autowired
    RestaurantRepository restaurants;

    @Test
    void everyEntityMapsExactlyTheColumnsOfItsTable() {
        var metamodel = emf.unwrap(SessionFactoryImplementor.class).getMappingMetamodel();
        assertThat(TABLES.values()).containsExactlyInAnyOrderElementsOf(DbResetRunner.OUR_TABLES);
        TABLES.forEach((entity, table) -> {
            EntityMappingType mapping = metamodel.getEntityDescriptor(entity);
            Set<String> mapped = new LinkedHashSet<>();
            mapping.getIdentifierMapping().forEachSelectable((i, s) -> mapped.add(s.getSelectionExpression()));
            mapping.forEachAttributeMapping(a -> a.forEachSelectable((i, s) -> mapped.add(s.getSelectionExpression())));
            List<String> columns = jdbc.sql("""
                            SELECT column_name FROM information_schema.columns
                            WHERE table_schema = 'public' AND table_name = :t
                            """).param("t", table).query(String.class).list();
            assertThat(mapped).as("%s ↔ %s", entity.getSimpleName(), table)
                    .containsExactlyInAnyOrderElementsOf(columns);
        });
    }

    @Test
    void actorsPersistThroughRepositoriesWithIdEqualToUserIdAndDbDefaults() {
        UUID riderId = UUID.randomUUID();
        UUID restaurantId = UUID.randomUUID();
        Instant lastSeen = Instant.parse("2026-12-22T10:15:30.123Z");
        markLive(riderId); // else the presence reconcile (D17) may flip online -> false before the read below
        new TransactionTemplate(transactionManager).executeWithoutResult(s -> {
            users.saveAll(List.of(new User(riderId, Role.RIDER, "R"), new User(restaurantId, Role.RESTAURANT, "S")));
            users.flush();
            riders.save(new Rider(riderId, 3, true, lastSeen));
            restaurants.save(new Restaurant(restaurantId, "S", 12.97, 77.59, 12));
        });

        Rider rider = riders.findById(riderId).orElseThrow();
        assertThat(rider.getUserId()).isEqualTo(riderId);
        assertThat(rider.getCapacity()).isEqualTo(3);
        assertThat(rider.getActiveLoad()).isZero();
        assertThat(rider.getPendingOffers()).isZero();
        assertThat(rider.isOnline()).isTrue();
        assertThat(rider.getLastSeenAt()).isEqualTo(lastSeen);
        assertThat(rider.getCreatedAt()).isNotNull();
        assertThat(rider.isNew()).isFalse();

        Restaurant restaurant = restaurants.findById(restaurantId).orElseThrow();
        assertThat(restaurant.getUserId()).isEqualTo(restaurantId);
        assertThat(restaurant.getPrepMinutes()).isEqualTo(12);
        assertThat(restaurant.getLat()).isEqualTo(12.97);

        User user = users.findById(riderId).orElseThrow();
        assertThat(user.getRole()).isEqualTo(Role.RIDER);
        assertThat(user.getEmail()).isNull();
        assertThat(user.getPasswordHash()).isNull();
        assertThat(user.getCreatedAt()).isNotNull();

        assertThat(users.findLoginUser(ADMIN_EMAIL.toUpperCase())).hasValueSatisfying(admin -> {
            assertThat(admin.getRole()).isEqualTo(Role.ADMIN);
            assertThat(admin.getPasswordHash()).isNotBlank();
        });
        assertThat(users.findLoginUser("nobody@test.local")).isEmpty();
    }

    @Test
    void ordersOffersAndPaymentEventsLoadEveryColumnType() {
        UUID customer = insertUser(Role.CUSTOMER);
        UUID restaurant = insertRestaurant();
        UUID rider = insertRider(2);
        UUID orderId = insertOrder(customer, restaurant, rider, "READY", "map-1");
        UUID offerId = insertOffer(orderId, rider, "ACCEPTED");
        jdbc.sql("""
                        INSERT INTO payment_events (event_id, order_id, type, amount, signature_ts, outcome)
                        VALUES ('evt_map_1', :order, 'payment.succeeded', 100.00, 1766400000, 'PAID')
                        """).param("order", orderId).update();

        Order order = em.find(Order.class, orderId);
        assertThat(order.getCustomerId()).isEqualTo(customer);
        assertThat(order.getRestaurantId()).isEqualTo(restaurant);
        assertThat(order.getRiderId()).isEqualTo(rider);
        assertThat(order.getStatus()).isEqualTo(OrderStatus.READY);
        assertThat(order.getPaymentStatus()).isEqualTo(PaymentStatus.PENDING);
        assertThat(order.getItems()).isEmpty();
        assertThat(order.getTotal()).isEqualByComparingTo("100.00");
        assertThat(order.getTotal().scale()).isEqualTo(2);
        assertThat(order.getSurgeMultiplier()).isEqualByComparingTo(BigDecimal.ONE);
        assertThat(order.getIdempotencyKey()).isEqualTo("map-1");
        assertThat(order.getDispatchAttempt()).isZero();
        assertThat(order.getCreatedAt()).isNotNull();
        assertThat(order.getUpdatedAt()).isNotNull();

        Offer offer = em.find(Offer.class, offerId);
        assertThat(offer.getStatus()).isEqualTo(OfferStatus.ACCEPTED);
        assertThat(offer.getOrderId()).isEqualTo(orderId);
        assertThat(offer.getRiderId()).isEqualTo(rider);
        assertThat(offer.getDistanceM()).isEqualTo(500);
        assertThat(offer.isBatched()).isFalse();
        assertThat(offer.getExpiresAt()).isAfter(offer.getCreatedAt());

        PaymentEvent payment = em.find(PaymentEvent.class, "evt_map_1");
        assertThat(payment.getOrderId()).isEqualTo(orderId);
        assertThat(payment.getAmount()).isEqualByComparingTo("100.00");
        assertThat(payment.getSignatureTs()).isEqualTo(1766400000L);
        assertThat(payment.getReceivedAt()).isNotNull();
        assertThat(payment.getEventId()).isEqualTo("evt_map_1");
        assertThat(payment.getType()).isEqualTo("payment.succeeded");
        assertThat(payment.getOutcome()).isEqualTo("PAID");
    }

    /**
     * Review M1: contended entities are @Immutable (insert-only). A stale copy loaded before a
     * concurrent native write must never overwrite that write when it is saved / merged later.
     */
    @Test
    void staleEntitySaveCannotOverwriteAConcurrentNativeWrite() {
        UUID customer = insertUser(Role.CUSTOMER);
        UUID restaurant = insertRestaurant();
        UUID riderId = insertRider(2);
        UUID orderId = insertOrder(customer, restaurant, null, "READY", "stale-1");

        Order staleOrder = em.find(Order.class, orderId);            // rider_id NULL, detached
        Rider staleRider = riders.findById(riderId).orElseThrow();   // active_load 0, detached

        // the "accept" happens concurrently via native conditional SQL
        assertThat(jdbc.sql("UPDATE orders SET rider_id = :r, updated_at = statement_timestamp() "
                        + "WHERE id = :o AND rider_id IS NULL")
                .param("r", riderId).param("o", orderId).update()).isEqualTo(1);
        assertThat(jdbc.sql("UPDATE riders SET active_load = active_load + 1 WHERE id = :r")
                .param("r", riderId).update()).isEqualTo(1);

        // later, some code saves the stale copies
        new TransactionTemplate(transactionManager).executeWithoutResult(s -> {
            em.merge(staleOrder);
            riders.save(staleRider);
        });

        assertThat(jdbc.sql("SELECT rider_id FROM orders WHERE id = :o").param("o", orderId)
                .query(UUID.class).single()).isEqualTo(riderId);
        assertThat(jdbc.sql("SELECT active_load FROM riders WHERE id = :r").param("r", riderId)
                .query(Integer.class).single()).isEqualTo(1);
    }

    @Test
    void orderEventsPersistWithJsonbPayloadAndDbSequenceAndTime() {
        UUID customer = insertUser(Role.CUSTOMER);
        UUID orderId = insertOrder(customer, insertRestaurant(), null, "PLACED", "map-2");

        // order_events rows are only ever inserted natively (OrderEventLog); the DB fills id, seq and at.
        UUID eventId = jdbc.sql("""
                        INSERT INTO order_events (order_id, type, from_status, to_status, actor_id, actor_role, payload)
                        VALUES (:order, 'STATUS_CHANGED', 'PLACED', 'CANCELLED', :actor, 'CUSTOMER',
                                CAST(:payload AS jsonb))
                        RETURNING id
                        """)
                .param("order", orderId).param("actor", customer)
                .param("payload", "{\"from\":\"PLACED\",\"to\":\"CANCELLED\",\"attempt\":2}")
                .query(UUID.class).single();

        Map<String, Object> row = jdbc.sql("""
                        SELECT type, from_status, to_status, actor_role, payload->>'to' AS payload_to,
                               jsonb_typeof(payload->'attempt') AS attempt_type, seq, at
                        FROM order_events WHERE id = :id
                        """).param("id", eventId).query().singleRow();
        assertThat(row.get("type")).isEqualTo("STATUS_CHANGED");
        assertThat(row.get("from_status")).isEqualTo("PLACED");
        assertThat(row.get("to_status")).isEqualTo("CANCELLED");
        assertThat(row.get("actor_role")).isEqualTo("CUSTOMER");
        assertThat(row.get("payload_to")).isEqualTo("CANCELLED");
        assertThat(row.get("attempt_type")).isEqualTo("number");
        assertThat(row.get("seq")).isNotNull();
        assertThat(row.get("at")).isNotNull();

        OrderEvent loaded = em.find(OrderEvent.class, eventId);
        assertThat(loaded.getType()).isEqualTo(OrderEventType.STATUS_CHANGED);
        assertThat(loaded.getFromStatus()).isEqualTo(OrderStatus.PLACED);
        assertThat(loaded.getToStatus()).isEqualTo(OrderStatus.CANCELLED);
        assertThat(loaded.getActorId()).isEqualTo(customer);
        assertThat(loaded.getActorRole()).isEqualTo(Role.CUSTOMER);
        assertThat(loaded.getPayload()).containsEntry("to", "CANCELLED");
        assertThat(loaded.getSeq()).isNotNull();
        assertThat(loaded.getAt()).isNotNull();
    }
}
