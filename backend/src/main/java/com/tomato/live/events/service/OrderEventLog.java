package com.tomato.live.events.service;

import com.tomato.live.common.security.AuthUser;
import com.tomato.live.events.repository.OrderEventRepository;
import com.tomato.live.events.entity.OrderEventType;
import com.tomato.live.orders.entity.OrderStatus;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.Map;
import java.util.UUID;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.json.JsonMapper;

/**
 * The order log (CONTEXT.md §6): one {@code order_events} row per status change, payment outcome,
 * offer event, dispatch retry, rider-offline event. It must run inside the caller's transaction
 * ({@link Propagation#MANDATORY}), so the event commits or rolls back together with the change it
 * describes. AI support (step 10) reads only these rows, so payloads must be complete and use the
 * CONTEXT.md §3 words (enum names, snake_case keys). Money values go in as 2-dp strings
 * ({@link #money(BigDecimal)}, e.g. {@code "245.00"}) so they round-trip exactly through jsonb.
 */
@Component
public class OrderEventLog {

    private final OrderEventRepository events;
    private final JsonMapper jsonMapper;

    public OrderEventLog(OrderEventRepository events, JsonMapper jsonMapper) {
        this.events = events;
        this.jsonMapper = jsonMapper;
    }

    /** An event that is not a status change. {@code actor} null = the system. */
    @Transactional(propagation = Propagation.MANDATORY)
    public void append(UUID orderId, OrderEventType type, Map<String, Object> payload, AuthUser actor) {
        append(orderId, type, null, null, payload, actor);
    }

    /**
     * An event with {@code from_status} / {@code to_status} filled (status changes, order placed).
     * Either status may be null. {@code actor} null = the system.
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public void append(UUID orderId, OrderEventType type, OrderStatus from, OrderStatus to,
                       Map<String, Object> payload, AuthUser actor) {
        String json = jsonMapper.writeValueAsString(payload == null ? Map.of() : payload);
        int rows = events.append(orderId, type.name(),
                from == null ? null : from.name(),
                to == null ? null : to.name(),
                actor == null ? null : actor.id(),
                actor == null ? null : actor.role().name(),
                json);
        if (rows != 1) {
            throw new IllegalStateException("order_events insert affected " + rows + " rows");
        }
    }

    /** A payload money value: 2-dp string, half-up (e.g. {@code "245.00"}); null stays null. */
    public static String money(BigDecimal amount) {
        return amount == null ? null : amount.setScale(2, RoundingMode.HALF_UP).toPlainString();
    }
}
