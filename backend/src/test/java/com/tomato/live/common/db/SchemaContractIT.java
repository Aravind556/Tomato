package com.tomato.live.common.db;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.tomato.live.common.security.Role;
import com.tomato.live.testsupport.IntegrationTestBase;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DataIntegrityViolationException;

/**
 * schema.sql against PRD §3.10 / CONTEXT §3-§4: every documented column exists, every vocabulary
 * word is accepted by its CHECK (a typo in a CHECK would only surface at step 2+ otherwise), wrong
 * words and wrong case are rejected, and the safety indexes are defined on the right columns.
 */
class SchemaContractIT extends IntegrationTestBase {

    private static final List<String> ORDER_STATUSES =
            List.of("PLACED", "ACCEPTED", "READY", "PICKED_UP", "DELIVERED", "CANCELLED");
    private static final List<String> PAYMENT_STATUSES = List.of("PENDING", "PAID", "FAILED");
    private static final List<String> OFFER_STATUSES = List.of("PENDING", "ACCEPTED", "DECLINED", "EXPIRED", "CANCELLED");

    @Autowired
    DbResetRunner runner;

    /** Some tests insert extra ADMIN-role users; other classes (AuthIT) expect exactly one admin. */
    @AfterEach
    void leaveCleanState() {
        runner.reset();
    }

    @Test
    void everyPrdColumnExists() {
        Map<String, List<String>> prd = Map.of(
                "users", List.of("id", "role", "name", "email", "password_hash"),
                "restaurants", List.of("id", "user_id", "name", "lat", "lng", "prep_minutes"),
                "riders", List.of("id", "user_id", "capacity", "active_load", "pending_offers", "online", "last_seen_at"),
                "orders", List.of("id", "customer_id", "restaurant_id", "rider_id", "status", "payment_status", "items",
                        "subtotal", "delivery_fee", "surge_multiplier", "total", "dropoff_lat", "dropoff_lng",
                        "idempotency_key", "request_hash", "promised_at", "assigned_at", "created_at", "updated_at",
                        "cancel_reason", "dispatch_attempt"),
                "order_events", List.of("id", "order_id", "type", "from_status", "to_status", "actor_id", "actor_role",
                        "payload", "at"),
                "offers", List.of("id", "order_id", "rider_id", "status", "distance_m", "batched", "created_at",
                        "expires_at", "responded_at"),
                "payment_events", List.of("event_id", "order_id", "type", "amount", "signature_ts", "outcome",
                        "received_at"));

        prd.forEach((table, columns) -> {
            List<String> actual = jdbc.sql("""
                            SELECT column_name FROM information_schema.columns
                            WHERE table_schema = 'public' AND table_name = :t
                            """).param("t", table).query(String.class).list();
            assertThat(actual).as(table).containsAll(columns);
        });
    }

    @Test
    void moneyIsNumeric10Scale2AndJsonColumnsAreJsonb() {
        for (String col : List.of("subtotal", "delivery_fee", "total")) {
            Map<String, Object> t = jdbc.sql("""
                            SELECT data_type, numeric_precision, numeric_scale FROM information_schema.columns
                            WHERE table_schema = 'public' AND table_name = 'orders' AND column_name = :c
                            """).param("c", col).query().singleRow();
            assertThat(t.get("data_type")).as(col).isEqualTo("numeric");
            assertThat(((Number) t.get("numeric_precision")).intValue()).as(col).isEqualTo(10);
            assertThat(((Number) t.get("numeric_scale")).intValue()).as(col).isEqualTo(2);
        }
        assertThat(columnType("orders", "items")).isEqualTo("jsonb");
        assertThat(columnType("order_events", "payload")).isEqualTo("jsonb");
        assertThat(columnType("payment_events", "amount")).isEqualTo("numeric");
    }

    private String columnType(String table, String column) {
        return jdbc.sql("""
                        SELECT data_type FROM information_schema.columns
                        WHERE table_schema = 'public' AND table_name = :t AND column_name = :c
                        """).param("t", table).param("c", column).query(String.class).single();
    }

    @Test
    void everyVocabularyWordIsAcceptedByItsCheck() {
        for (Role role : Role.values()) {
            assertThatCode(() -> insertUser(role)).as(role.name()).doesNotThrowAnyException();
        }
        UUID restaurant = insertRestaurant();
        UUID customer = insertUser(Role.CUSTOMER);
        UUID rider = insertRider(5);

        for (String status : ORDER_STATUSES) {
            for (String payment : PAYMENT_STATUSES) {
                assertThatCode(() -> insertOrderWith(customer, restaurant, status, payment))
                        .as("%s / %s", status, payment).doesNotThrowAnyException();
            }
        }
        for (String offerStatus : OFFER_STATUSES) {
            UUID order = insertOrder(customer, restaurant, null, "READY", "offer-" + offerStatus);
            assertThatCode(() -> insertOffer(order, rider, offerStatus)).as(offerStatus).doesNotThrowAnyException();
        }
        UUID order = insertOrder(customer, restaurant, null, "PLACED", "events");
        for (String from : ORDER_STATUSES) {
            for (Role role : Role.values()) {
                assertThatCode(() -> insertEvent(order, from, from, role.name()))
                        .as("%s / %s", from, role).doesNotThrowAnyException();
            }
        }
        assertThatCode(() -> insertEvent(order, null, null, null)).doesNotThrowAnyException();
    }

    @Test
    void unknownOrWrongCaseWordsAreRejected() {
        UUID restaurant = insertRestaurant();
        UUID customer = insertUser(Role.CUSTOMER);

        for (String payment : List.of("paid", "REFUNDED", "")) {
            assertThatThrownBy(() -> insertOrderWith(customer, restaurant, "PLACED", payment))
                    .as(payment).isInstanceOf(DataIntegrityViolationException.class);
        }
        assertThatThrownBy(() -> insertUser("admin")).isInstanceOf(DataIntegrityViolationException.class);
        UUID order = insertOrder(customer, restaurant, null, "PLACED", "bad-events");
        assertThatThrownBy(() -> insertEvent(order, "placed", null, null))
                .isInstanceOf(DataIntegrityViolationException.class);
        assertThatThrownBy(() -> insertEvent(order, null, "SHIPPED", null))
                .isInstanceOf(DataIntegrityViolationException.class);
        assertThatThrownBy(() -> insertEvent(order, null, null, "SYSTEM"))
                .isInstanceOf(DataIntegrityViolationException.class);
        UUID rider = insertRider(1);
        assertThatThrownBy(() -> insertOffer(order, rider, "pending"))
                .isInstanceOf(DataIntegrityViolationException.class);
    }

    @Test
    void safetyIndexesAreOnTheRightColumnsAndPredicates() {
        assertThat(indexDef("offers_one_pending_per_order_uq"))
                .startsWith("CREATE UNIQUE INDEX").contains("(order_id)").contains("WHERE (status = 'PENDING'::text)");
        assertThat(indexDef("offers_one_accepted_per_order_uq"))
                .startsWith("CREATE UNIQUE INDEX").contains("(order_id)").contains("WHERE (status = 'ACCEPTED'::text)");
        assertThat(indexDef("offers_status_expires_idx")).contains("(status, expires_at)");
        assertThat(indexDef("orders_customer_idempotency_uq"))
                .startsWith("CREATE UNIQUE INDEX").contains("(customer_id, idempotency_key)").doesNotContain("WHERE");
        assertThat(indexDef("payment_events_pkey")).startsWith("CREATE UNIQUE INDEX").contains("(event_id)");

        String riderCheck = jdbc.sql("""
                        SELECT pg_get_constraintdef(oid) FROM pg_constraint WHERE conname = 'riders_capacity_chk'
                        """).query(String.class).single();
        assertThat(riderCheck).contains("active_load >= 0").contains("pending_offers >= 0")
                .contains("(active_load + pending_offers) <= capacity");
    }

    @Test
    void enumChecksListExactlyTheVocabulary() {
        assertThat(checkWords("orders_status_chk")).containsExactlyInAnyOrderElementsOf(ORDER_STATUSES);
        assertThat(checkWords("orders_payment_status_chk")).containsExactlyInAnyOrderElementsOf(PAYMENT_STATUSES);
        assertThat(checkWords("offers_status_chk")).containsExactlyInAnyOrderElementsOf(OFFER_STATUSES);
        assertThat(checkWords("users_role_chk"))
                .containsExactlyInAnyOrderElementsOf(Arrays.stream(Role.values()).map(Enum::name).toList());
    }

    /** The quoted literals in a CHECK constraint definition. */
    private List<String> checkWords(String constraint) {
        String def = jdbc.sql("SELECT pg_get_constraintdef(oid) FROM pg_constraint WHERE conname = :c")
                .param("c", constraint).query(String.class).single();
        return java.util.regex.Pattern.compile("'([^']*)'").matcher(def).results().map(m -> m.group(1)).toList();
    }

    private String indexDef(String name) {
        return jdbc.sql("SELECT indexdef FROM pg_indexes WHERE schemaname = 'public' AND indexname = :n")
                .param("n", name).query(String.class).single();
    }

    private void insertUser(String role) {
        jdbc.sql("INSERT INTO users (role, name) VALUES (:r, 'x')").param("r", role).update();
    }

    private void insertOrderWith(UUID customer, UUID restaurant, String status, String paymentStatus) {
        jdbc.sql("""
                        INSERT INTO orders (customer_id, restaurant_id, status, payment_status, total,
                                            dropoff_lat, dropoff_lng, idempotency_key, request_hash)
                        VALUES (:c, :r, :s, :p, 1.00, 12.9, 77.6, :k, 'h')
                        """)
                .param("c", customer).param("r", restaurant).param("s", status).param("p", paymentStatus)
                .param("k", UUID.randomUUID().toString()).update();
    }

    private void insertEvent(UUID order, String from, String to, String actorRole) {
        jdbc.sql("""
                        INSERT INTO order_events (order_id, type, from_status, to_status, actor_role)
                        VALUES (:o, 'STATUS_CHANGED', :f, :t, :a)
                        """)
                .param("o", order).param("f", from).param("t", to).param("a", actorRole).update();
    }
}
