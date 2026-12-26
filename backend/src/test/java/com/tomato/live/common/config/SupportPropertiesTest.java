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

/** Step-10 settings {@code app.support.*} and {@code app.support.llm.*}. */
class SupportPropertiesTest {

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
    void defaultsMatchApplicationYmlAndCallNoLlm() {
        AppProperties.Support s = bind(Map.of()).support();
        AppProperties.Llm llm = new AppProperties.Llm("https://api.groq.com/openai/v1", "", "openai/gpt-oss-120b",
                Duration.ofSeconds(5), Duration.ofSeconds(8), 8, 1024, "low", 10, Duration.ofMinutes(30));
        assertThat(s).isEqualTo(new AppProperties.Support(Duration.ofMinutes(5), Duration.ofMinutes(5),
                Duration.ofMinutes(2), 2, 3_000, 5_000, Duration.ofMinutes(3), 50, 200, llm));
        assertThat(s.llm().enabled()).isFalse();
        assertThat(bind(Map.of("app.support.llm.api-key", "  ")).support().llm().enabled()).as("blank = none")
                .isFalse();
    }

    @Test
    void theKeyIsTrimmedAndNeverPrinted() {
        AppProperties p = bind(Map.of("app.support.llm.api-key", " very-secret-key "));
        assertThat(p.support().llm().apiKey()).isEqualTo("very-secret-key");
        assertThat(p.support().llm().enabled()).isTrue();
        assertThat(p.toString()).doesNotContain("very-secret-key");
    }

    @ParameterizedTest
    @CsvSource({
            "slow-payment, 0s", "slow-accept, 0s", "slow-assign, 0s", "stalled-for, 0s", "offer-timeouts, 0",
            "far-pickup-m, 0", "long-distance-m, 0", "stalled-within-m, 0", "max-listed, 0", "max-listed, 1001",
            "llm.base-url, api.groq.com", "llm.model, ''", "llm.timeout, 0s", "llm.budget, 0s",
            "llm.max-tool-calls, 0", "llm.max-tool-calls, 21", "llm.max-tokens, 99", "llm.memory-messages, 1",
            "llm.memory-messages, 51", "llm.memory-ttl, 0s"
    })
    void anInvalidValueFailsAtStartupNamingTheProperty(String key, String value) {
        assertThatThrownBy(() -> bind(Map.of("app.support." + key, value))).as("%s=%s", key, value)
                .rootCause().isInstanceOf(IllegalArgumentException.class).hasMessageContaining("app.support." + key);
    }
}
