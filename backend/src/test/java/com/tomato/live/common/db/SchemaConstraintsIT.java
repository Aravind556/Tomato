package com.tomato.live.common.db;

import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.tomato.live.common.security.Role;
import com.tomato.live.testsupport.IntegrationTestBase;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DataIntegrityViolationException;

class SchemaConstraintsIT extends IntegrationTestBase {

    @Test
    void riderCannotBeOverCapacityOnInsert() {
        UUID user = insertUser(Role.RIDER);

        assertThatThrownBy(() -> jdbc.sql("""
                        INSERT INTO riders (id, user_id, capacity, active_load, pending_offers)
                        VALUES (:id, :id, 2, 2, 1)
                        """).param("id", user).update())
                .isInstanceOf(DataIntegrityViolationException.class)
                .hasMessageContaining("riders_capacity_chk");
    }

    @Test
    void riderCannotBeOverCapacityOnUpdateOrNegative() {
        UUID rider = insertRider(1);

        assertThatCode(() -> jdbc.sql("UPDATE riders SET pending_offers = 1 WHERE id = :id").param("id", rider).update())
                .doesNotThrowAnyException();
        assertThatThrownBy(() -> jdbc.sql("UPDATE riders SET active_load = 1 WHERE id = :id").param("id", rider).update())
                .isInstanceOf(DataIntegrityViolationException.class);
        assertThatThrownBy(() -> jdbc.sql("UPDATE riders SET pending_offers = -1 WHERE id = :id").param("id", rider).update())
                .isInstanceOf(DataIntegrityViolationException.class);
        assertThatThrownBy(() -> jdbc.sql("UPDATE riders SET capacity = 0, pending_offers = 0 WHERE id = :id")
                .param("id", rider).update())
                .isInstanceOf(DataIntegrityViolationException.class);
    }

    @Test
    void atMostOnePendingAndOneAcceptedOfferPerOrder() {
        UUID order = insertOrder(insertUser(Role.CUSTOMER), insertRestaurant(), null, "READY", "k-offers");
        UUID riderA = insertRider(2);
        UUID riderB = insertRider(2);

        insertOffer(order, riderA, "PENDING");
        assertThatThrownBy(() -> insertOffer(order, riderB, "PENDING"))
                .isInstanceOf(DataIntegrityViolationException.class);

        insertOffer(order, riderB, "ACCEPTED");
        assertThatThrownBy(() -> insertOffer(order, riderA, "ACCEPTED"))
                .isInstanceOf(DataIntegrityViolationException.class);

        assertThatCode(() -> {
            insertOffer(order, riderA, "EXPIRED");
            insertOffer(order, riderA, "EXPIRED");
            insertOffer(order, riderB, "DECLINED");
        }).doesNotThrowAnyException();
    }

    @Test
    void idempotencyKeyIsUniquePerCustomer() {
        UUID restaurant = insertRestaurant();
        UUID customer = insertUser(Role.CUSTOMER);
        insertOrder(customer, restaurant, null, "PLACED", "same-key");

        assertThatThrownBy(() -> insertOrder(customer, restaurant, null, "PLACED", "same-key"))
                .isInstanceOf(DataIntegrityViolationException.class);
        assertThatCode(() -> insertOrder(insertUser(Role.CUSTOMER), restaurant, null, "PLACED", "same-key"))
                .doesNotThrowAnyException();
    }

    @Test
    void enumColumnsOnlyAcceptVocabularyWords() {
        UUID restaurant = insertRestaurant();
        UUID customer = insertUser(Role.CUSTOMER);

        assertThatThrownBy(() -> insertOrder(customer, restaurant, null, "accepted", "k-lower"))
                .isInstanceOf(DataIntegrityViolationException.class);
        assertThatThrownBy(() -> insertOrder(customer, restaurant, null, "SHIPPED", "k-bad"))
                .isInstanceOf(DataIntegrityViolationException.class);
        assertThatThrownBy(() -> jdbc.sql("INSERT INTO users (role, name) VALUES ('GUEST', 'x')").update())
                .isInstanceOf(DataIntegrityViolationException.class);
        UUID order = insertOrder(customer, restaurant, null, "PLACED", "k-ok");
        assertThatThrownBy(() -> insertOffer(order, insertRider(1), "MAYBE"))
                .isInstanceOf(DataIntegrityViolationException.class);
    }

    @Test
    void paymentEventIdIsThePrimaryKey() {
        String sql = "INSERT INTO payment_events (event_id, type, outcome) VALUES ('evt_1_" + UUID.randomUUID()
                + "', 'payment.succeeded', 'PAYMENT_SUCCEEDED')";
        jdbc.sql(sql).update();

        assertThatThrownBy(() -> jdbc.sql(sql).update()).isInstanceOf(DataIntegrityViolationException.class);
    }
}
