package com.tomato.live.orders.entity;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.Arrays;
import java.util.UUID;
import org.junit.jupiter.api.Test;

class DispatchStateTest {

    @Test
    void wordsMatchContext() {
        assertThat(Arrays.stream(DispatchState.values()).map(Enum::name))
                .containsExactly("WAITING", "SEARCHING", "OFFERED", "ASSIGNED");
    }

    @Test
    void derivedFromStatusAndRider() {
        UUID rider = UUID.randomUUID();
        assertThat(DispatchState.of(OrderStatus.PLACED, null)).isEqualTo(DispatchState.WAITING);
        assertThat(DispatchState.of(OrderStatus.ACCEPTED, null)).isEqualTo(DispatchState.WAITING);
        assertThat(DispatchState.of(OrderStatus.READY, null)).isEqualTo(DispatchState.SEARCHING);
        assertThat(DispatchState.of(OrderStatus.READY, rider)).isEqualTo(DispatchState.ASSIGNED);
        assertThat(DispatchState.of(OrderStatus.PICKED_UP, rider)).isNull();
        assertThat(DispatchState.of(OrderStatus.DELIVERED, rider)).isNull();
        assertThat(DispatchState.of(OrderStatus.CANCELLED, null)).isNull();
    }
}
