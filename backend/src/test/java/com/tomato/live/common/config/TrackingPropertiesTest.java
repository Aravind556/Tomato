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

/** Step-6 settings {@code app.tracking.*}: PRD §3.6 defaults and fail-fast validation. */
class TrackingPropertiesTest {

    private static AppProperties.Tracking bind(Map<String, String> tracking) {
        Map<String, String> map = new HashMap<>();
        map.put("app.jwt.secret", "a-real-jwt-secret-0123456789abcdefghijklmnop");
        map.put("app.webhook.secret", "whsec_test");
        map.put("app.admin.email", "admin@tomato.local");
        map.put("app.admin.password", "pw");
        tracking.forEach((key, value) -> map.put("app.tracking." + key, value));
        return new Binder(new MapConfigurationPropertySource(map)).bind("app", AppProperties.class).get().tracking();
    }

    @Test
    void defaultsAreThePrdValues() {
        AppProperties.Tracking t = bind(Map.of());

        assertThat(t.heartbeatInterval()).isEqualTo(Duration.ofSeconds(15));
        assertThat(t.emitterTimeout()).isEqualTo(Duration.ofMinutes(30));
        assertThat(t.roadFactor()).isEqualTo(1.3);
        assertThat(t.handover()).isEqualTo(Duration.ofMinutes(2));
        assertThat(t.etaPushThreshold()).isEqualTo(Duration.ofSeconds(15));
        assertThat(t.maxSubscribersPerOrder()).isEqualTo(20);
        assertThat(t.trailTtl()).isEqualTo(Duration.ofHours(2));
        assertThat(t.etaBreachInterval()).isEqualTo(Duration.ofSeconds(15));
        assertThat(t.etaBreachBatchSize()).isEqualTo(200);
        assertThat(t).as("the DEFAULTS constant matches the bound defaults").isEqualTo(AppProperties.Tracking.DEFAULTS);
    }

    @Test
    void boundaryValuesAreAccepted() {
        AppProperties.Tracking t = bind(Map.of("road-factor", "1", "handover", "0s", "eta-push-threshold", "0s",
                "max-subscribers-per-order", "1", "heartbeat-interval", "1ms", "emitter-timeout", "1ms"));

        assertThat(t.roadFactor()).isEqualTo(1.0);
        assertThat(t.handover()).isZero();
        assertThat(t.etaPushThreshold()).isZero();
        assertThat(t.maxSubscribersPerOrder()).isEqualTo(1);
        assertThat(bind(Map.of("road-factor", "3")).roadFactor()).isEqualTo(3.0);
    }

    @ParameterizedTest
    @CsvSource({
            "heartbeat-interval, 0s", "heartbeat-interval, -1s",
            "emitter-timeout, 0s", "emitter-timeout, -1s",
            "road-factor, 0.99", "road-factor, 3.01", "road-factor, NaN",
            "handover, -1s",
            "eta-push-threshold, -1s",
            "max-subscribers-per-order, 0", "max-subscribers-per-order, -5",
            "trail-ttl, 0s", "eta-breach-interval, 0s", "eta-breach-batch-size, 0"
    })
    void anInvalidValueFailsAtStartupNamingTheProperty(String key, String value) {
        assertThatThrownBy(() -> bind(Map.of(key, value))).as("%s=%s", key, value)
                .hasRootCauseInstanceOf(IllegalArgumentException.class)
                .rootCause().hasMessageContaining("app.tracking." + key);
    }
}
