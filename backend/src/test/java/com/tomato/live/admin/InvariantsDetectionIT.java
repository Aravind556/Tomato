package com.tomato.live.admin;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.tomato.live.common.db.DbResetRunner;
import com.tomato.live.common.security.Role;
import com.tomato.live.testsupport.IntegrationTestBase;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DataIntegrityViolationException;
import tools.jackson.databind.JsonNode;

/**
 * {@code GET /api/admin/invariants} is the grader's pass/fail signal, so it must (a) catch every kind
 * of violation, including the ones the DB constraints normally make impossible, and (b) report no
 * false positives on legitimate histories (delivered/cancelled orders, expired/declined offers).
 * <p>
 * Planting a violation the schema forbids needs the constraint dropped. Every test starts from a
 * freshly reset schema and {@link #restoreSchema()} resets again afterwards, which recreates every
 * constraint, so a dropped constraint can never leak into another test or test class (tests run
 * sequentially in one JVM; see pom: no parallel failsafe execution).
 */
class InvariantsDetectionIT extends IntegrationTestBase {

    @Autowired
    DbResetRunner runner;

    private String admin;
    private UUID customer;
    private UUID restaurant;

    @BeforeEach
    void cleanStart() {
        runner.reset();
        admin = adminToken();
        customer = insertUser(Role.CUSTOMER);
        restaurant = insertRestaurant();
    }

    @AfterEach
    void restoreSchema() {
        runner.reset();
        // Sanity: the safety nets are back for every other test.
        assertThat(jdbc.sql("SELECT count(*) FROM pg_constraint WHERE conname = 'riders_capacity_chk'")
                .query(Long.class).single()).isEqualTo(1L);
        assertThat(jdbc.sql("SELECT count(*) FROM pg_indexes WHERE indexname IN "
                        + "('offers_one_accepted_per_order_uq', 'offers_one_pending_per_order_uq')")
                .query(Long.class).single()).isEqualTo(2L);
    }

    private long[] invariants() {
        ApiResponse res = get("/api/admin/invariants", admin);
        assertThat(res.status()).as(res.raw()).isEqualTo(200);
        JsonNode b = res.body();
        assertThat(b.get("double_assigned_orders").isIntegralNumber()).isTrue();
        assertThat(b.get("riders_over_capacity").isIntegralNumber()).isTrue();
        return new long[] {b.get("double_assigned_orders").asLong(), b.get("riders_over_capacity").asLong()};
    }

    private String order(UUID riderId, String status, String key) {
        return insertOrder(customer, restaurant, riderId, status, key).toString();
    }

    @Test
    void twoAcceptedOffersOnOneOrderAreCaughtOnceTheUniqueIndexIsBypassed() {
        UUID riderA = insertRider(2);
        UUID riderB = insertRider(2);
        UUID riderC = insertRider(2);
        UUID order = UUID.fromString(order(null, "READY", "dbl-1"));
        insertOffer(order, riderA, "ACCEPTED");
        // The DB itself refuses the second ACCEPTED offer...
        assertThatThrownBy(() -> insertOffer(order, riderB, "ACCEPTED"))
                .isInstanceOf(DataIntegrityViolationException.class);

        // ...so drop the guard to prove the endpoint would still see it.
        jdbc.sql("DROP INDEX offers_one_accepted_per_order_uq").update();
        insertOffer(order, riderB, "ACCEPTED");
        insertOffer(order, riderC, "ACCEPTED");

        long[] inv = invariants();
        assertThat(inv[0]).as("three ACCEPTED offers on one order count as ONE double-assigned order").isEqualTo(1);
        assertThat(inv[1]).as("no rider counters or live orders over capacity").isZero();

        // A second, independent bad order is counted separately.
        UUID order2 = UUID.fromString(order(null, "PICKED_UP", "dbl-2"));
        insertOffer(order2, riderA, "ACCEPTED");
        insertOffer(order2, riderC, "ACCEPTED");
        assertThat(invariants()[0]).isEqualTo(2);
    }

    @Test
    void acceptedOfferForADifferentRiderThanOrdersRiderIdIsCaught() {
        UUID riderA = insertRider(2);
        UUID riderB = insertRider(2);
        UUID order = UUID.fromString(order(riderA, "READY", "mismatch"));
        insertOffer(order, riderB, "ACCEPTED");

        long[] inv = invariants();
        assertThat(inv[0]).isEqualTo(1);
        assertThat(inv[1]).isZero();
    }

    @Test
    void counterOverCapacityAndNegativeCountersAreCaughtOnceTheCheckIsBypassed() {
        UUID over = insertRider(1);
        UUID negativeLoad = insertRider(2);
        UUID negativePending = insertRider(2);
        assertThatThrownBy(() -> jdbc.sql("UPDATE riders SET active_load = 1, pending_offers = 1 WHERE id = :id")
                .param("id", over).update()).isInstanceOf(DataIntegrityViolationException.class);

        jdbc.sql("ALTER TABLE riders DROP CONSTRAINT riders_capacity_chk").update();
        jdbc.sql("UPDATE riders SET active_load = 1, pending_offers = 1 WHERE id = :id").param("id", over).update();
        jdbc.sql("UPDATE riders SET active_load = -1 WHERE id = :id").param("id", negativeLoad).update();
        jdbc.sql("UPDATE riders SET pending_offers = -1 WHERE id = :id").param("id", negativePending).update();

        long[] inv = invariants();
        assertThat(inv[0]).isZero();
        assertThat(inv[1]).isEqualTo(3);
    }

    @Test
    void riderHoldingMoreLiveOrdersThanCapacityIsCaughtEvenWithConsistentCounters() {
        UUID rider = insertRider(2);
        order(rider, "READY", "live-1");
        order(rider, "PICKED_UP", "live-2");
        assertThat(invariants()).containsExactly(0, 0);

        order(rider, "PICKED_UP", "live-3");
        long[] inv = invariants();
        assertThat(inv[0]).isZero();
        assertThat(inv[1]).isEqualTo(1);
    }

    @Test
    void legitimateHistoriesAreNotFalsePositives() {
        // One rider (capacity 1) who has delivered many orders and holds exactly one live order, with
        // a history of expired / declined / cancelled offers from other riders on the same orders.
        UUID rider = insertRider(1);
        UUID other = insertRider(1);
        for (int i = 0; i < 5; i++) {
            UUID done = UUID.fromString(order(rider, "DELIVERED", "done-" + i));
            insertOffer(done, other, "EXPIRED");
            insertOffer(done, other, "DECLINED");
            insertOffer(done, rider, "ACCEPTED");
        }
        UUID cancelled = UUID.fromString(order(rider, "CANCELLED", "cancelled"));
        insertOffer(cancelled, other, "CANCELLED");
        UUID live = UUID.fromString(order(rider, "PICKED_UP", "live"));
        insertOffer(live, other, "EXPIRED");
        insertOffer(live, rider, "ACCEPTED");
        jdbc.sql("UPDATE riders SET active_load = 1 WHERE id = :id").param("id", rider).update();
        // The other rider holds a live PENDING offer on a READY order (reserved capacity).
        UUID searching = UUID.fromString(order(null, "READY", "searching"));
        insertOffer(searching, other, "PENDING");
        jdbc.sql("UPDATE riders SET pending_offers = 1 WHERE id = :id").param("id", other).update();

        assertThat(invariants()).containsExactly(0, 0);
    }

    @Test
    void endpointIsAdminOnlyAndReturnsExactlyTheTwoSnakeCaseCounters() {
        ApiResponse res = get("/api/admin/invariants", admin);
        assertThat(names(res.body())).containsExactlyInAnyOrder("double_assigned_orders", "riders_over_capacity");

        assertErrorEnvelope(get("/api/admin/invariants", null), 401, "UNAUTHENTICATED");
        for (Role role : List.of(Role.CUSTOMER, Role.RESTAURANT, Role.RIDER)) {
            assertErrorEnvelope(get("/api/admin/invariants", tokenFor(UUID.randomUUID(), role)), 403, "FORBIDDEN");
        }
    }
}
