package com.tomato.live.orders.service;

import static com.tomato.live.common.security.Role.ADMIN;
import static com.tomato.live.common.security.Role.CUSTOMER;
import static com.tomato.live.common.security.Role.RESTAURANT;
import static com.tomato.live.common.security.Role.RIDER;
import static com.tomato.live.orders.entity.OrderStatus.ACCEPTED;
import static com.tomato.live.orders.entity.OrderStatus.CANCELLED;
import static com.tomato.live.orders.entity.OrderStatus.DELIVERED;
import static com.tomato.live.orders.entity.OrderStatus.PICKED_UP;
import static com.tomato.live.orders.entity.OrderStatus.PLACED;
import static com.tomato.live.orders.entity.OrderStatus.READY;

import com.tomato.live.common.error.ErrorCode;
import com.tomato.live.common.security.AuthUser;
import com.tomato.live.common.security.Role;
import com.tomato.live.orders.entity.OrderStatus;
import com.tomato.live.orders.entity.PaymentStatus;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * The order state machine (CONTEXT.md §3, PRD §3.3) as a static table plus guards. Pure: no I/O.
 * Anything not in the table is 409 ILLEGAL_TRANSITION (same status and terminal states included);
 * a role not listed for a legal move, or a caller not involved in the order, is 403 FORBIDDEN.
 */
public final class OrderTransitions {

    /** from → (to → roles allowed). */
    static final Map<OrderStatus, Map<OrderStatus, Set<Role>>> TABLE = Map.of(
            PLACED, Map.of(
                    ACCEPTED, Set.of(RESTAURANT, ADMIN),
                    CANCELLED, Set.of(CUSTOMER, RESTAURANT, ADMIN)),
            ACCEPTED, Map.of(
                    READY, Set.of(RESTAURANT, ADMIN),
                    CANCELLED, Set.of(RESTAURANT, ADMIN)),
            READY, Map.of(
                    PICKED_UP, Set.of(RIDER, ADMIN),
                    CANCELLED, Set.of(ADMIN)),
            PICKED_UP, Map.of(
                    DELIVERED, Set.of(RIDER, ADMIN)));

    private OrderTransitions() {
    }

    /** True if {@code from → to} is an edge of the state machine (for any role). */
    public static boolean exists(OrderStatus from, OrderStatus to) {
        return TABLE.getOrDefault(from, Map.of()).containsKey(to);
    }

    /** Roles allowed for {@code from → to}; empty if the edge does not exist. */
    public static Set<Role> allowedRoles(OrderStatus from, OrderStatus to) {
        return TABLE.getOrDefault(from, Map.of()).getOrDefault(to, Set.of());
    }

    /** PLACED → ACCEPTED requires {@code payment_status = PAID}. */
    public static boolean requiresPayment(OrderStatus from, OrderStatus to) {
        return from == PLACED && to == ACCEPTED;
    }

    /** READY → PICKED_UP and PICKED_UP → DELIVERED require an assigned rider (the caller, unless admin). */
    public static boolean requiresAssignedRider(OrderStatus from, OrderStatus to) {
        return (from == READY && to == PICKED_UP) || (from == PICKED_UP && to == DELIVERED);
    }

    /** True if the caller may see the order: admin, the owner customer, the owning restaurant, the assigned rider. */
    public static boolean involved(AuthUser caller, UUID customerId, UUID restaurantId, UUID riderId) {
        return switch (caller.role()) {
            case ADMIN -> true;
            case CUSTOMER -> caller.id().equals(customerId);
            case RESTAURANT -> caller.id().equals(restaurantId);
            case RIDER -> caller.id().equals(riderId);
        };
    }

    /**
     * The full decision for one request against the current row: null when allowed, otherwise the error
     * code. Precedence: not involved → FORBIDDEN; no such edge → ILLEGAL_TRANSITION; role not allowed →
     * FORBIDDEN; assigned-rider guard (no rider yet, admin) → ILLEGAL_TRANSITION; unpaid → PAYMENT_REQUIRED.
     */
    public static ErrorCode check(OrderStatus from, PaymentStatus payment, UUID customerId, UUID restaurantId,
                                  UUID riderId, AuthUser caller, OrderStatus to) {
        if (!involved(caller, customerId, restaurantId, riderId)) {
            return ErrorCode.FORBIDDEN;
        }
        if (!exists(from, to)) {
            return ErrorCode.ILLEGAL_TRANSITION;
        }
        if (!allowedRoles(from, to).contains(caller.role())) {
            return ErrorCode.FORBIDDEN;
        }
        if (requiresAssignedRider(from, to)) {
            if (riderId == null) {
                // Only admin gets here (a rider is "involved" only when assigned): nothing to pick up yet.
                return ErrorCode.ILLEGAL_TRANSITION;
            }
            if (caller.role() == RIDER && !caller.id().equals(riderId)) {
                return ErrorCode.FORBIDDEN;
            }
        }
        if (requiresPayment(from, to) && payment != PaymentStatus.PAID) {
            return ErrorCode.PAYMENT_REQUIRED;
        }
        return null;
    }
}
