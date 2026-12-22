package com.tomato.live.common.config;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Duration;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.context.properties.bind.PropertySourcesPlaceholdersResolver;
import org.springframework.boot.context.properties.source.ConfigurationPropertySources;
import org.springframework.boot.context.properties.source.MapConfigurationPropertySource;
import org.springframework.boot.env.YamlPropertySourceLoader;
import org.springframework.core.env.PropertySource;
import org.springframework.core.io.ClassPathResource;

/** Step-4 settings: {@code app.riders.*}, {@code app.redis-breaker.*}, the Redis command timeout (D17 / D18). */
class RiderPresencePropertiesTest {

    private static Map<String, String> base() {
        Map<String, String> map = new HashMap<>();
        map.put("app.jwt.secret", "a-real-jwt-secret-0123456789abcdefghijklmnop");
        map.put("app.webhook.secret", "whsec_test");
        map.put("app.admin.email", "admin@tomato.local");
        map.put("app.admin.password", "pw");
        return map;
    }

    private static AppProperties bind(Map<String, String> map) {
        return new Binder(new MapConfigurationPropertySource(map)).bind("app", AppProperties.class).get();
    }

    @Test
    void defaultsApplyWhenNothingIsConfigured() {
        AppProperties p = bind(base());

        assertThat(p.riders()).isEqualTo(AppProperties.Riders.DEFAULTS);
        assertThat(p.riders().pingMaxSpeedMps()).isEqualTo(70);
        assertThat(p.riders().speedEwmaAlpha()).isEqualTo(0.3);
        assertThat(p.riders().batchSize()).isEqualTo(500);
        assertThat(p.riders().cameOnlineFlushInterval()).isEqualTo(Duration.ofSeconds(1));
        assertThat(p.riders().sweepInterval()).isEqualTo(Duration.ofSeconds(5));
        assertThat(p.riders().reconcileInterval()).isEqualTo(Duration.ofSeconds(60));
        assertThat(p.riders().maxRoundsPerTick()).isEqualTo(20);
        assertThat(p.riders().evalSeedChunk()).isEqualTo(500);
        assertThat(p.riders().workerShutdownTimeout()).isEqualTo(Duration.ofSeconds(5));
        assertThat(p.riders().riderHashTtl()).as("10 x the offline window").isEqualTo(Duration.ofMinutes(10));
        assertThat(p.riders().neverPingedOfflineAfter()).as("D19").isEqualTo(Duration.ofMinutes(10));
        assertThat(p.redisBreaker()).isEqualTo(AppProperties.RedisBreaker.DEFAULTS);
        assertThat(p.redisBreaker().retryAfterMin()).isEqualTo(Duration.ofSeconds(1));
        assertThat(p.redisBreaker().retryAfterMax()).isEqualTo(Duration.ofSeconds(5));
        assertThat(p.dispatch().riderOffline()).as("offline window").isEqualTo(Duration.ofSeconds(60));
    }

    @Test
    void overridesBind() {
        Map<String, String> map = base();
        map.put("app.riders.batch-size", "50");
        map.put("app.riders.sweep-interval", "250ms");
        map.put("app.redis-breaker.failure-threshold", "2");
        map.put("app.redis-breaker.open-for", "1s");

        AppProperties p = bind(map);

        assertThat(p.riders().batchSize()).isEqualTo(50);
        assertThat(p.riders().sweepInterval()).isEqualTo(Duration.ofMillis(250));
        assertThat(p.redisBreaker().failureThreshold()).isEqualTo(2);
        assertThat(p.redisBreaker().openFor()).isEqualTo(Duration.ofSeconds(1));
    }

    @Test
    void invalidRiderSettingsAreRejected() {
        Map<String, String> bad = Map.of(
                "app.riders.speed-ewma-alpha", "0",
                "app.riders.ping-max-speed-mps", "-1",
                "app.riders.batch-size", "0",
                "app.riders.sweep-interval", "0s",
                "app.riders.came-online-flush-interval", "-1s",
                "app.riders.eta-speed-min-kmh", "40",
                "app.riders.max-clock-skew", "0s");
        bad.forEach((key, value) -> {
            Map<String, String> map = base();
            map.put(key, value);
            assertThatThrownBy(() -> bind(map)).as(key + "=" + value).hasRootCauseInstanceOf(IllegalArgumentException.class);
        });
        Map<String, String> alphaTooBig = base();
        alphaTooBig.put("app.riders.speed-ewma-alpha", "1.5");
        assertThatThrownBy(() -> bind(alphaTooBig)).hasRootCauseMessage("app.riders.speed-ewma-alpha must be in (0, 1]");
    }

    /**
     * Review fix: Redis' Lua unpack() fails near 8000 elements, so batch-size (and the eval seed chunk) is capped
     * at 5000 (was 10000). sweep.lua also removes in chunks of 1000 (RiderPresenceIT).
     */
    @Test
    void batchSizeAndSeedChunkAreCappedAt5000() {
        for (String key : List.of("app.riders.batch-size", "app.riders.eval-seed-chunk")) {
            Map<String, String> max = base();
            max.put(key, "5000");
            AppProperties ok = bind(max);
            assertThat(key.endsWith("batch-size") ? ok.riders().batchSize() : ok.riders().evalSeedChunk())
                    .isEqualTo(5_000);

            Map<String, String> over = base();
            over.put(key, "5001");
            assertThatThrownBy(() -> bind(over)).as(key + "=5001")
                    .hasRootCauseInstanceOf(IllegalArgumentException.class)
                    .rootCause().hasMessageContaining("1..5000");
        }
        assertThat(AppProperties.Riders.MAX_BATCH_SIZE).isEqualTo(5_000);
    }

    @Test
    void newWorkerSettingsBindAndInvalidOnesAreRejected() {
        Map<String, String> map = base();
        map.put("app.riders.max-rounds-per-tick", "3");
        map.put("app.riders.eval-seed-chunk", "100");
        map.put("app.riders.worker-shutdown-timeout", "750ms");
        map.put("app.riders.rider-hash-ttl", "30m");
        AppProperties p = bind(map);
        assertThat(p.riders().maxRoundsPerTick()).isEqualTo(3);
        assertThat(p.riders().evalSeedChunk()).isEqualTo(100);
        assertThat(p.riders().workerShutdownTimeout()).isEqualTo(Duration.ofMillis(750));
        assertThat(p.riders().riderHashTtl()).isEqualTo(Duration.ofMinutes(30));

        Map<String, String> bad = Map.of(
                "app.riders.max-rounds-per-tick", "0",
                "app.riders.eval-seed-chunk", "0",
                "app.riders.worker-shutdown-timeout", "0s",
                "app.riders.rider-hash-ttl", "0s");
        bad.forEach((key, value) -> {
            Map<String, String> m = base();
            m.put(key, value);
            assertThatThrownBy(() -> bind(m)).as(key + "=" + value).hasRootCauseInstanceOf(IllegalArgumentException.class);
        });
        Map<String, String> tooManyRounds = base();
        tooManyRounds.put("app.riders.max-rounds-per-tick", "1001");
        assertThatThrownBy(() -> bind(tooManyRounds)).hasRootCauseInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void theRiderHashTtlMustOutliveTheOfflineWindow() {
        Map<String, String> equal = base();
        equal.put("app.riders.rider-hash-ttl", "60s"); // = default offline window
        assertThatThrownBy(() -> bind(equal)).hasRootCauseInstanceOf(IllegalArgumentException.class)
                .rootCause().hasMessageContaining("rider-hash-ttl");

        Map<String, String> longWindow = base();
        longWindow.put("app.dispatch.rider-offline", "15m"); // longer than the 10 min default TTL
        assertThatThrownBy(() -> bind(longWindow)).hasRootCauseInstanceOf(IllegalArgumentException.class);

        Map<String, String> ok = base();
        ok.put("app.riders.rider-hash-ttl", "61s");
        assertThat(bind(ok).riders().riderHashTtl()).isEqualTo(Duration.ofSeconds(61));
    }

    /** D19: the never-pinged window binds, must be >= the offline window, positive and at most 1 h. */
    @Test
    void theNeverPingedWindowMustBeAtLeastTheOfflineWindowAndAtMostOneHour() {
        Map<String, String> custom = base();
        custom.put("app.riders.never-pinged-offline-after", "5m");
        assertThat(bind(custom).riders().neverPingedOfflineAfter()).isEqualTo(Duration.ofMinutes(5));

        Map<String, String> equal = base();
        equal.put("app.riders.never-pinged-offline-after", "60s"); // = default offline window: allowed
        assertThat(bind(equal).riders().neverPingedOfflineAfter()).isEqualTo(Duration.ofSeconds(60));

        Map<String, String> shorter = base();
        shorter.put("app.riders.never-pinged-offline-after", "59s");
        assertThatThrownBy(() -> bind(shorter)).hasRootCauseInstanceOf(IllegalArgumentException.class)
                .rootCause().hasMessageContaining("never-pinged-offline-after")
                .hasMessageContaining("RIDER_NEVER_PINGED_OFFLINE_SECONDS").hasMessageContaining("rider-offline");

        Map<String, String> shortWindows = base(); // short windows as in the never-pinged IT
        shortWindows.put("app.dispatch.rider-offline", "2s");
        shortWindows.put("app.riders.never-pinged-offline-after", "6s");
        AppProperties p = bind(shortWindows);
        assertThat(p.riders().neverPingedOfflineAfter()).isEqualTo(Duration.ofSeconds(6));
        assertThat(p.dispatch().riderOffline()).isEqualTo(Duration.ofSeconds(2));

        Map<String, String> longerOfflineWindow = base();
        longerOfflineWindow.put("app.dispatch.rider-offline", "2m");
        longerOfflineWindow.put("app.riders.never-pinged-offline-after", "90s");
        assertThatThrownBy(() -> bind(longerOfflineWindow)).hasRootCauseInstanceOf(IllegalArgumentException.class)
                .rootCause().hasMessageContaining("never-pinged-offline-after");

        Map<String, String> oneHour = base();
        oneHour.put("app.riders.never-pinged-offline-after", "1h");
        assertThat(bind(oneHour).riders().neverPingedOfflineAfter()).isEqualTo(Duration.ofHours(1));
        assertThat(AppProperties.Riders.MAX_NEVER_PINGED_OFFLINE_AFTER).isEqualTo(Duration.ofHours(1));

        for (String bad : List.of("61m", "0s", "-1s")) {
            Map<String, String> m = base();
            m.put("app.riders.never-pinged-offline-after", bad);
            assertThatThrownBy(() -> bind(m)).as(bad).hasRootCauseInstanceOf(IllegalArgumentException.class)
                    .rootCause().hasMessageContaining("never-pinged-offline-after");
        }
    }

    @Test
    void applicationYmlUsesTheDefaultsAndA300msRedisCommandTimeout() throws Exception {
        List<PropertySource<?>> sources = new YamlPropertySourceLoader()
                .load("application.yml", new ClassPathResource("application.yml"));
        Binder binder = new Binder(ConfigurationPropertySources.from(sources),
                new PropertySourcesPlaceholdersResolver(sources));

        assertThat(binder.bind("app.riders", AppProperties.Riders.class).get()).isEqualTo(AppProperties.Riders.DEFAULTS);
        assertThat(binder.bind("app.redis-breaker", AppProperties.RedisBreaker.class).get())
                .isEqualTo(AppProperties.RedisBreaker.DEFAULTS);
        assertThat(binder.bind("spring.data.redis.timeout", Duration.class).get()).isEqualTo(Duration.ofMillis(300));
        assertThat(binder.bind("app.dispatch.rider-offline", Duration.class).get()).isEqualTo(Duration.ofSeconds(60));
        assertThat(binder.bind("app.riders.never-pinged-offline-after", Duration.class).get())
                .as("RIDER_NEVER_PINGED_OFFLINE_SECONDS default").isEqualTo(Duration.ofSeconds(600));
    }
}
