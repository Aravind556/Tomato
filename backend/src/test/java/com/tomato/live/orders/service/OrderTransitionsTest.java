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
import static org.assertj.core.api.Assertions.assertThat;

import com.tomato.live.common.error.ErrorCode;
import com.tomato.live.common.security.AuthUser;
import com.tomato.live.common.security.Role;
import com.tomato.live.orders.entity.OrderStatus;
import com.tomato.live.orders.entity.PaymentStatus;
import java.util.EnumSet;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.junit.jupiter.api.Test;

/** Every cell of the CONTEXT.md §3 transition table, plus the guards and their precedence. */
class OrderTransitionsTest {

    /** Written independently of the production table, straight from CONTEXT.md §3. */
    private static final Map<String, Set<Role>> EXPECTED = Map.of(
            "PLACED->ACCEPTED", Set.of(RESTAURANT, ADMIN),
            "PLACED->CANCELLED", Set.of(CUSTOMER, RESTAURANT, ADMIN),
            "ACCEPTED->READY", Set.of(RESTAURANT, ADMIN),
            "ACCEPTED->CANCELLED", Set.of(RESTAURANT, ADMIN),
            "READY->PICKED_UP", Set.of(RIDER, ADMIN),
            "READY->CANCELLED", Set.of(ADMIN),
            "PICKED_UP->DELIVERED", Set.of(RIDER, ADMIN));

    private final UUID customer = UUID.randomUUID();
    private final UUID restaurant = UUID.randomUUID();
    private final UUID rider = UUID.randomUUID();

    private AuthUser owner(Role role) {
        return switch (role) {
            case CUSTOMER -> new AuthUser(customer, CUSTOMER);
            case RESTAURANT -> new AuthUser(restaurant, RESTAURANT);
            case RIDER -> new AuthUser(rider, RIDER);
            case ADMIN -> new AuthUser(UUID.randomUUID(), ADMIN);
        };
    }

    private ErrorCode check(OrderStatus from, PaymentStatus pay, UUID riderId, AuthUser caller, OrderStatus to) {
        return OrderTransitions.check(from, pay, customer, restaurant, riderId, caller, to);
    }

    @Test
    void everyCellOfTheTableForAnInvolvedCallerWithAllGuardsSatisfied() {
        int allowed = 0;
        for (OrderStatus from : OrderStatus.values()) {
            for (OrderStatus to : OrderStatus.values()) {
                Set<Role> roles = EXPECTED.get(from + "->" + to);
                assertThat(OrderTransitions.exists(from, to)).as("%s->%s exists", from, to).isEqualTo(roles != null);
                assertThat(OrderTransitions.allowedRoles(from, to)).as("%s->%s roles", from, to)
                        .containsExactlyInAnyOrderElementsOf(roles == null ? Set.of() : roles);
                for (Role role : Role.values()) {
                    ErrorCode result = check(from, PaymentStatus.PAID, rider, owner(role), to);
                    ErrorCode expected = roles == null ? ErrorCode.ILLEGAL_TRANSITION
                            : roles.contains(role) ? null : ErrorCode.FORBIDDEN;
                    assertThat(result).as("%s->%s by %s", from, to, role).isEqualTo(expected);
                    if (result == null) {
                        allowed++;
                    }
                }
            }
        }
        assertThat(allowed).isEqualTo(EXPECTED.values().stream().mapToInt(Set::size).sum());
    }

    @Test
    void sameStatusAndTerminalStatesAreIllegalForEveryone() {
        for (OrderStatus s : OrderStatus.values()) {
            assertThat(check(s, PaymentStatus.PAID, rider, owner(ADMIN), s)).as("%s->%s", s, s)
                    .isEqualTo(ErrorCode.ILLEGAL_TRANSITION);
        }
        for (OrderStatus terminal : EnumSet.of(DELIVERED, CANCELLED)) {
            for (OrderStatus to : OrderStatus.values()) {
                for (Role role : Role.values()) {
                    assertThat(check(terminal, PaymentStatus.PAID, rider, owner(role), to))
                            .as("%s->%s by %s", terminal, to, role).isEqualTo(ErrorCode.ILLEGAL_TRANSITION);
                }
            }
        }
        // no cancellation after pick-up, not even by admin
        assertThat(check(PICKED_UP, PaymentStatus.PAID, rider, owner(ADMIN), CANCELLED))
                .isEqualTo(ErrorCode.ILLEGAL_TRANSITION);
    }

    @Test
    void acceptRequiresPaidForRestaurantAndAdmin() {
        for (PaymentStatus unpaid : EnumSet.of(PaymentStatus.PENDING, PaymentStatus.FAILED)) {
            assertThat(check(PLACED, unpaid, null, owner(RESTAURANT), ACCEPTED)).isEqualTo(ErrorCode.PAYMENT_REQUIRED);
            assertThat(check(PLACED, unpaid, null, owner(ADMIN), ACCEPTED)).isEqualTo(ErrorCode.PAYMENT_REQUIRED);
            // the wrong actor is told 403, not about the payment
            assertThat(check(PLACED, unpaid, null, owner(CUSTOMER), ACCEPTED)).isEqualTo(ErrorCode.FORBIDDEN);
            // cancelling an unpaid order needs no payment
            assertThat(check(PLACED, unpaid, null, owner(CUSTOMER), CANCELLED)).isNull();
        }
        assertThat(OrderTransitions.requiresPayment(PLACED, ACCEPTED)).isTrue();
        assertThat(OrderTransitions.requiresPayment(ACCEPTED, READY)).isFalse();
    }

    @Test
    void riderMovesNeedTheAssignedRider() {
        AuthUser otherRider = new AuthUser(UUID.randomUUID(), RIDER);
        // another rider than the assigned one, or no rider assigned yet: 403 for riders
        assertThat(check(READY, PaymentStatus.PAID, rider, otherRider, PICKED_UP)).isEqualTo(ErrorCode.FORBIDDEN);
        assertThat(check(PICKED_UP, PaymentStatus.PAID, rider, otherRider, DELIVERED)).isEqualTo(ErrorCode.FORBIDDEN);
        assertThat(check(READY, PaymentStatus.PAID, null, owner(RIDER), PICKED_UP)).isEqualTo(ErrorCode.FORBIDDEN);
        // admin bypasses the identity check but not "a rider is assigned"
        assertThat(check(READY, PaymentStatus.PAID, null, owner(ADMIN), PICKED_UP))
                .isEqualTo(ErrorCode.ILLEGAL_TRANSITION);
        assertThat(check(PICKED_UP, PaymentStatus.PAID, null, owner(ADMIN), DELIVERED))
                .isEqualTo(ErrorCode.ILLEGAL_TRANSITION);
        assertThat(check(READY, PaymentStatus.PAID, rider, owner(ADMIN), PICKED_UP)).isNull();
        assertThat(OrderTransitions.requiresAssignedRider(READY, PICKED_UP)).isTrue();
        assertThat(OrderTransitions.requiresAssignedRider(PICKED_UP, DELIVERED)).isTrue();
        assertThat(OrderTransitions.requiresAssignedRider(READY, CANCELLED)).isFalse();
    }

    @Test
    void callersNotInvolvedInTheOrderGet403BeforeAnyStateInformation() {
        AuthUser strangerCustomer = new AuthUser(UUID.randomUUID(), CUSTOMER);
        AuthUser strangerRestaurant = new AuthUser(UUID.randomUUID(), RESTAURANT);
        for (OrderStatus from : OrderStatus.values()) {
            for (OrderStatus to : OrderStatus.values()) {
                assertThat(check(from, PaymentStatus.PAID, rider, strangerCustomer, to)).isEqualTo(ErrorCode.FORBIDDEN);
                assertThat(check(from, PaymentStatus.PAID, rider, strangerRestaurant, to))
                        .isEqualTo(ErrorCode.FORBIDDEN);
            }
        }
    }

    @Test
    void involvedPerRole() {
        assertThat(OrderTransitions.involved(owner(CUSTOMER), customer, restaurant, null)).isTrue();
        assertThat(OrderTransitions.involved(owner(RESTAURANT), customer, restaurant, null)).isTrue();
        assertThat(OrderTransitions.involved(owner(RIDER), customer, restaurant, rider)).isTrue();
        assertThat(OrderTransitions.involved(owner(RIDER), customer, restaurant, null)).isFalse();
        assertThat(OrderTransitions.involved(owner(ADMIN), customer, restaurant, null)).isTrue();
        assertThat(OrderTransitions.involved(new AuthUser(UUID.randomUUID(), CUSTOMER), customer, restaurant, null))
                .isFalse();
        // ids are compared per role: a restaurant id presented with a customer token is not the owner
        assertThat(OrderTransitions.involved(new AuthUser(restaurant, CUSTOMER), customer, restaurant, null))
                .isFalse();
    }
}
