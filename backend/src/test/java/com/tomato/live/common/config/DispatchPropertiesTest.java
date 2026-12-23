package com.tomato.live.common.config;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Duration;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.context.properties.source.MapConfigurationPropertySource;

/** Step-5 settings {@code app.dispatch.*}: defaults and fail-fast validation. */
class DispatchPropertiesTest {

    private static Map<String, String> base() {
        Map<String, String> map = new HashMap<>();
        map.put("app.jwt.secret", "a-real-jwt-secret-0123456789abcdefghijklmnop");
        map.put("app.webhook.secret", "whsec_test");
        map.put("app.admin.email", "admin@tomato.local");
        map.put("app.admin.password", "pw");
        return map;
    }

    private static AppProperties.Dispatch bind(Map<String, String> map) {
        return new Binder(new MapConfigurationPropertySource(map)).bind("app", AppProperties.class).get().dispatch();
    }

    @Test
    void defaults() {
        AppProperties.Dispatch d = bind(base());

        assertThat(d.offerTtl()).isEqualTo(Duration.ofSeconds(30));
        assertThat(d.workers()).isEqualTo(8);
        assertThat(d.radiiKm()).containsExactly(3.0, 5.0, 8.0);
        assertThat(d.maxRadiusKm()).isEqualTo(8.0);
        assertThat(d.candidateCount()).isEqualTo(50);
        assertThat(d.retryDelay()).isEqualTo(Duration.ofSeconds(5));
        assertThat(d.reofferCooldown()).isEqualTo(Duration.ofMinutes(2));
        assertThat(d.unpingedFallbackAfter()).as("D19(b)").isEqualTo(Duration.ofSeconds(15));
        assertThat(d.expirySweepInterval()).isEqualTo(Duration.ofSeconds(1));
        assertThat(d.reconcileInterval()).isEqualTo(Duration.ofSeconds(5));
        assertThat(d.reconcileMinAge()).isGreaterThan(d.retryDelay());
        assertThat(d.readBlock()).isEqualTo(Duration.ofMillis(200));
        // step-5 review settings
        assertThat(d.consumerCommandTimeout()).isEqualTo(Duration.ofSeconds(2));
        assertThat(d.maxDeliveries()).isEqualTo(5);
        assertThat(d.claimBatchSize()).isEqualTo(50);
        assertThat(d.breakerOpenWait()).isEqualTo(Duration.ofMillis(500));
        assertThat(d.consumerBackoffInitial()).isEqualTo(Duration.ofMillis(100));
        assertThat(d.consumerBackoffMax()).isEqualTo(Duration.ofSeconds(2));
        assertThat(d.maxBatchesPerTick()).isEqualTo(20);
        assertThat(d.minRetryDelay()).isEqualTo(Duration.ofMillis(100));
        assertThat(d.riderOrdersRepairInterval()).isEqualTo(Duration.ofSeconds(60));
        assertThat(d.consumerPrefix()).isEmpty();
    }

    /** Review item 2: the blocking read must end well before the consumers' own command timeout. */
    @Test
    void theReadBlockMustStayWellBelowTheConsumerCommandTimeout() {
        Map<String, String> ok = base();
        ok.put("app.dispatch.read-block", "1s");
        ok.put("app.dispatch.consumer-command-timeout", "1500ms");
        assertThat(bind(ok).readBlock()).isEqualTo(Duration.ofSeconds(1));

        for (String[] bad : new String[][] {{"1s", "1400ms"}, {"1s", "1s"}, {"2s", "2s"}, {"200ms", "300ms"}}) {
            Map<String, String> map = base();
            map.put("app.dispatch.read-block", bad[0]);
            map.put("app.dispatch.consumer-command-timeout", bad[1]);
            assertThatThrownBy(() -> bind(map)).as("read-block %s vs timeout %s", bad[0], bad[1])
                    .hasRootCauseInstanceOf(IllegalArgumentException.class)
                    .rootCause().hasMessageContaining("consumer-command-timeout");
        }
    }

    /** Review items 3, 6, 7: the new tunables bind and invalid values fail at startup. */
    @Test
    void reviewTunablesBindAndAreValidated() {
        Map<String, String> map = base();
        map.put("app.dispatch.max-deliveries", "3");
        map.put("app.dispatch.claim-batch-size", "10");
        map.put("app.dispatch.breaker-open-wait", "250ms");
        map.put("app.dispatch.consumer-backoff-initial", "50ms");
        map.put("app.dispatch.consumer-backoff-max", "1s");
        map.put("app.dispatch.max-batches-per-tick", "5");
        map.put("app.dispatch.min-retry-delay", "200ms");
        map.put("app.dispatch.rider-orders-repair-interval", "30s");
        map.put("app.dispatch.consumer-prefix", "api-2.eu_west");
        AppProperties.Dispatch d = bind(map);
        assertThat(d.maxDeliveries()).isEqualTo(3);
        assertThat(d.claimBatchSize()).isEqualTo(10);
        assertThat(d.breakerOpenWait()).isEqualTo(Duration.ofMillis(250));
        assertThat(d.consumerBackoffInitial()).isEqualTo(Duration.ofMillis(50));
        assertThat(d.consumerBackoffMax()).isEqualTo(Duration.ofSeconds(1));
        assertThat(d.maxBatchesPerTick()).isEqualTo(5);
        assertThat(d.minRetryDelay()).isEqualTo(Duration.ofMillis(200));
        assertThat(d.riderOrdersRepairInterval()).isEqualTo(Duration.ofSeconds(30));
        assertThat(d.consumerPrefix()).isEqualTo("api-2.eu_west");

        Map<String, String> bad = new HashMap<>();
        bad.put("app.dispatch.max-deliveries", "0");
        bad.put("app.dispatch.claim-batch-size", "0");
        bad.put("app.dispatch.breaker-open-wait", "0s");
        bad.put("app.dispatch.consumer-backoff-initial", "0s");
        bad.put("app.dispatch.max-batches-per-tick", "0");
        bad.put("app.dispatch.min-retry-delay", "6s"); // longer than retry-delay (5 s)
        bad.put("app.dispatch.rider-orders-repair-interval", "0s");
        bad.put("app.dispatch.consumer-prefix", "bad name!");
        bad.forEach((key, value) -> {
            Map<String, String> m = base();
            m.put(key, value);
            assertThatThrownBy(() -> bind(m)).as(key + "=" + value)
                    .hasRootCauseInstanceOf(IllegalArgumentException.class);
        });
        Map<String, String> backoffInverted = base();
        backoffInverted.put("app.dispatch.consumer-backoff-initial", "3s");
        assertThatThrownBy(() -> bind(backoffInverted)).hasRootCauseInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void overridesBind() {
        Map<String, String> map = base();
        map.put("app.dispatch.workers", "2");
        map.put("app.dispatch.radii-km", "1,2.5,4");
        map.put("app.dispatch.offer-ttl", "10s");
        AppProperties.Dispatch d = bind(map);

        assertThat(d.workers()).isEqualTo(2);
        assertThat(d.radiiKm()).containsExactly(1.0, 2.5, 4.0);
        assertThat(d.maxRadiusKm()).isEqualTo(4.0);
        assertThat(d.offerTtl()).isEqualTo(Duration.ofSeconds(10));
    }

    @Test
    void invalidValuesFailAtStartup() {
        Map<String, String> bad = new HashMap<>();
        bad.put("app.dispatch.workers", "0");
        bad.put("app.dispatch.offer-ttl", "0s");
        bad.put("app.dispatch.candidate-count", "0");
        bad.put("app.dispatch.max-offer-attempts", "0");
        bad.put("app.dispatch.retry-delay", "0s");
        bad.put("app.dispatch.read-block", "0ms");
        bad.put("app.dispatch.expiry-batch-size", "0");
        bad.put("app.dispatch.reconcile-batch-size", "100000");
        bad.forEach((key, value) -> {
            Map<String, String> map = base();
            map.put(key, value);
            assertThatThrownBy(() -> bind(map)).as(key + "=" + value)
                    .hasRootCauseInstanceOf(IllegalArgumentException.class);
        });
        for (String radii : List.of("5,3,8", "3,3,8", "-1,3", "3,5,80")) {
            Map<String, String> map = base();
            map.put("app.dispatch.radii-km", radii);
            assertThatThrownBy(() -> bind(map)).as("radii " + radii)
                    .hasRootCauseInstanceOf(IllegalArgumentException.class);
        }
        Map<String, String> reconcileTooEager = base();
        reconcileTooEager.put("app.dispatch.reconcile-min-age", "5s");
        assertThatThrownBy(() -> bind(reconcileTooEager)).hasRootCauseInstanceOf(IllegalArgumentException.class);
    }
}
