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
        assertThat(DispatchState.of(OrderStatus.PLACED, null, false)).isEqualTo(DispatchState.WAITING);
        assertThat(DispatchState.of(OrderStatus.ACCEPTED, null, false)).isEqualTo(DispatchState.WAITING);
        assertThat(DispatchState.of(OrderStatus.READY, null, false)).isEqualTo(DispatchState.SEARCHING);
        assertThat(DispatchState.of(OrderStatus.READY, rider, false)).isEqualTo(DispatchState.ASSIGNED);
        assertThat(DispatchState.of(OrderStatus.PICKED_UP, rider, false)).isNull();
        assertThat(DispatchState.of(OrderStatus.DELIVERED, rider, false)).isNull();
        assertThat(DispatchState.of(OrderStatus.CANCELLED, null, false)).isNull();
    }

    @Test
    void offeredOnlyWhenReadyUnassignedWithALiveOffer() {
        UUID rider = UUID.randomUUID();
        assertThat(DispatchState.of(OrderStatus.READY, null, true)).isEqualTo(DispatchState.OFFERED);
        assertThat(DispatchState.of(OrderStatus.READY, null, false)).isEqualTo(DispatchState.SEARCHING);
        assertThat(DispatchState.of(OrderStatus.READY, rider, true)).isEqualTo(DispatchState.ASSIGNED);
        assertThat(DispatchState.of(OrderStatus.ACCEPTED, null, true)).isEqualTo(DispatchState.WAITING);
        assertThat(DispatchState.of(OrderStatus.PICKED_UP, rider, true)).isNull();
        assertThat(DispatchState.of(OrderStatus.CANCELLED, null, true)).isNull();
    }
}
