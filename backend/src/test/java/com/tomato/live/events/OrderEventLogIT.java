package com.tomato.live.events;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.tomato.live.common.security.Role;
import com.tomato.live.events.entity.OrderEventType;
import com.tomato.live.events.service.OrderEventLog;
import com.tomato.live.testsupport.IntegrationTestBase;
import java.math.BigDecimal;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.transaction.IllegalTransactionStateException;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * {@link OrderEventLog} directly: a system event (no actor, no statuses) stores real NULLs (plain Java
 * nulls are bound as typed nulls, no '' workaround), money goes in as 2-dp jsonb strings, and the log
 * refuses to run outside a transaction.
 */
class OrderEventLogIT extends IntegrationTestBase {

    @Autowired
    OrderEventLog eventLog;

    @Autowired
    PlatformTransactionManager transactionManager;

    @Test
    void systemEventStoresNullActorAndStatusesAndMoneyAsTwoDecimalStrings() {
        UUID orderId = insertOrder(insertUser(Role.CUSTOMER), insertRestaurant(), null, "PLACED",
                "log-" + UUID.randomUUID());
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("amount", OrderEventLog.money(new BigDecimal("245")));
        payload.put("fee", OrderEventLog.money(new BigDecimal("42.785")));   // half-up → 42.79

        new TransactionTemplate(transactionManager).executeWithoutResult(s ->
                eventLog.append(orderId, OrderEventType.PAYMENT_SUCCEEDED, payload, null));

        Map<String, Object> row = jdbc.sql("""
                        SELECT from_status, to_status, actor_id, actor_role,
                               jsonb_typeof(payload->'amount') AS amount_type,
                               payload->>'amount' AS amount, payload->>'fee' AS fee
                        FROM order_events WHERE order_id = :id""").param("id", orderId).query().singleRow();
        assertThat(row.get("from_status")).isNull();
        assertThat(row.get("to_status")).isNull();
        assertThat(row.get("actor_id")).isNull();
        assertThat(row.get("actor_role")).isNull();
        assertThat(row.get("amount_type")).isEqualTo("string");
        assertThat(row.get("amount")).isEqualTo("245.00");
        assertThat(row.get("fee")).isEqualTo("42.79");
    }

    @Test
    void appendOutsideATransactionIsRefused() {
        UUID orderId = insertOrder(insertUser(Role.CUSTOMER), insertRestaurant(), null, "PLACED",
                "log-" + UUID.randomUUID());
        assertThatThrownBy(() -> eventLog.append(orderId, OrderEventType.DISPATCH_STARTED, Map.of(), null))
                .isInstanceOf(IllegalTransactionStateException.class);
        assertThat(jdbc.sql("SELECT count(*) FROM order_events WHERE order_id = :id").param("id", orderId)
                .query(Integer.class).single()).isZero();
    }

    @Test
    void moneyHelperFormatsTwoDecimalsHalfUpAndKeepsNull() {
        assertThat(OrderEventLog.money(new BigDecimal("245"))).isEqualTo("245.00");
        assertThat(OrderEventLog.money(new BigDecimal("0.005"))).isEqualTo("0.01");
        assertThat(OrderEventLog.money(new BigDecimal("99999999.99"))).isEqualTo("99999999.99");
        assertThat(OrderEventLog.money(new BigDecimal("1E+3"))).isEqualTo("1000.00");
        assertThat(OrderEventLog.money(null)).isNull();
    }
}
