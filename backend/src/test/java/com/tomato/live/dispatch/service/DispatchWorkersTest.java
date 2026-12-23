package com.tomato.live.dispatch.service;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.Map;
import java.util.function.UnaryOperator;
import org.junit.jupiter.api.Test;

/** Review item 7: stable, valid consumer names per instance (no random part that piles up across restarts). */
class DispatchWorkersTest {

    private static final UnaryOperator<String> NO_ENV = k -> null;

    @Test
    void theConfiguredPrefixWins() {
        assertThat(DispatchWorkers.consumerPrefix("api-1", "host-a", NO_ENV)).isEqualTo("api-1");
    }

    @Test
    void withoutAPrefixTheHostNameIsUsedAndIsStable() {
        String first = DispatchWorkers.consumerPrefix("", "4f2a9c1d0e3b", NO_ENV);
        String second = DispatchWorkers.consumerPrefix(" ", "4f2a9c1d0e3b", NO_ENV);
        assertThat(first).isEqualTo("4f2a9c1d0e3b").isEqualTo(second);
        assertThat(DispatchWorkers.consumerPrefix(null, null, Map.of("COMPUTERNAME", "WIN-BOX")::get))
                .isEqualTo("WIN-BOX");
    }

    @Test
    void namesAreSanitizedAndBounded() {
        assertThat(DispatchWorkers.consumerPrefix("", "my host:01/a", NO_ENV)).isEqualTo("my_host_01_a");
        assertThat(DispatchWorkers.consumerPrefix("", "x".repeat(100), NO_ENV)).hasSize(64);
        assertThat(DispatchWorkers.consumerPrefix("", "", k -> "")).isNotBlank()
                .matches("[A-Za-z0-9._-]{1,64}");
    }
}
