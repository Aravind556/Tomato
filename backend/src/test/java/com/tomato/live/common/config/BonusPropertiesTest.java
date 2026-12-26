package com.tomato.live.common.config;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Duration;
import java.util.HashMap;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.context.properties.source.MapConfigurationPropertySource;

/** Step-7 settings {@code app.rate-limit.*}, {@code app.surge.*}, {@code app.batching.*}. */
class BonusPropertiesTest {

    private static AppProperties bind(Map<String, String> extra) {
        Map<String, String> map = new HashMap<>();
        map.put("app.jwt.secret", "a-real-jwt-secret-0123456789abcdefghijklmnop");
        map.put("app.webhook.secret", "whsec_test");
        map.put("app.admin.email", "admin@tomato.local");
        map.put("app.admin.password", "pw");
        map.putAll(extra);
        return new Binder(new MapConfigurationPropertySource(map)).bind("app", AppProperties.class).get();
    }

    @Test
    void defaults() {
        AppProperties p = bind(Map.of());
        assertThat(p.rateLimit()).isEqualTo(new AppProperties.RateLimit(true, 10, 300, 2, 20, 10));
        assertThat(p.surge())
                .isEqualTo(new AppProperties.Surge(true, Duration.ofSeconds(10), 1.5, 3.0, 1.5, 3, 12));
        assertThat(p.batching()).isEqualTo(new AppProperties.Batching(true, 500, 45, 2_000, 1_500));
    }

    @ParameterizedTest
    @CsvSource({
            "rate-limit.orders-per-second, 0", "rate-limit.orders-burst, 0", "rate-limit.pings-per-second, NaN",
            "rate-limit.pings-burst, 0", "rate-limit.support-per-minute, 0",
            "surge.interval, 0s", "surge.threshold, 0", "surge.full-ratio, 1.5",
            "surge.max-multiplier, 1.05", "surge.min-orders, 0", "surge.max-radius-km, 0",
            "batching.pickup-radius-m, -1", "batching.max-bearing-degrees, 181", "batching.max-detour-m, -1",
            "batching.bonus-m, -1"
    })
    void anInvalidValueFailsAtStartupNamingTheProperty(String key, String value) {
        assertThatThrownBy(() -> bind(Map.of("app." + key, value))).as("%s=%s", key, value)
                .rootCause().isInstanceOf(IllegalArgumentException.class).hasMessageContaining("app." + key);
    }
}
