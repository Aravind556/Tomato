package com.tomato.live.common.config;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Duration;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.springframework.boot.context.properties.bind.BindException;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.context.properties.source.MapConfigurationPropertySource;
import org.springframework.boot.env.YamlPropertySourceLoader;
import org.springframework.core.env.PropertySource;
import org.springframework.core.io.ClassPathResource;

/**
 * {@code app.require-real-secrets} (prod profile only): placeholder secrets ("change-me…") must fail
 * startup, while local/test configs may keep them. Bound through Spring's {@link Binder}, the same
 * path {@code @ConfigurationProperties} uses at startup, so @DefaultValue and the record constructors run.
 */
class AppPropertiesTest {

    private static final String REAL_JWT = "a-real-jwt-secret-0123456789abcdefghijklmnop";
    private static final String PLACEHOLDER_JWT = "change-me-to-a-32-byte-random-secret-please";

    private static Map<String, String> props(String jwtSecret, String adminPassword, boolean requireRealSecrets) {
        Map<String, String> map = new HashMap<>();
        map.put("app.jwt.secret", jwtSecret);
        map.put("app.webhook.secret", "whsec_test");
        map.put("app.admin.email", "Admin@Tomato.Local");
        map.put("app.admin.password", adminPassword);
        map.put("app.require-real-secrets", String.valueOf(requireRealSecrets));
        return map;
    }

    private static AppProperties bind(Map<String, String> map) {
        return new Binder(new MapConfigurationPropertySource(map)).bind("app", AppProperties.class).get();
    }

    /** The IllegalArgumentException thrown by the record constructor, wherever the binder wrapped it. */
    private static IllegalArgumentException constructorFailure(Throwable thrown) {
        return Stream.iterate(thrown, Objects::nonNull, Throwable::getCause)
                .filter(IllegalArgumentException.class::isInstance)
                .map(IllegalArgumentException.class::cast)
                .findFirst()
                .orElseThrow(() -> new AssertionError("no IllegalArgumentException in the cause chain", thrown));
    }

    @Test
    void requireRealSecretsRejectsAPlaceholderJwtSecretAndNamesTheEnvVar() {
        assertThatThrownBy(() -> bind(props(PLACEHOLDER_JWT, "a-real-admin-password", true)))
                .isInstanceOf(BindException.class)
                .satisfies(t -> assertThat(constructorFailure(t))
                        .hasMessageContaining("JWT_SECRET")
                        .hasMessageContaining("placeholder")
                        .hasMessageNotContaining(PLACEHOLDER_JWT));
    }

    @Test
    void requireRealSecretsRejectsAPlaceholderAdminPasswordCaseInsensitively() {
        for (String placeholder : List.of("change-me", "CHANGE-ME-admin", "my-Change-Me-pw")) {
            assertThatThrownBy(() -> bind(props(REAL_JWT, placeholder, true)))
                    .as(placeholder)
                    .isInstanceOf(BindException.class)
                    .satisfies(t -> assertThat(constructorFailure(t)).hasMessageContaining("ADMIN_PASSWORD"));
        }
    }

    @Test
    void requireRealSecretsAcceptsRealSecrets() {
        AppProperties p = bind(props(REAL_JWT, "a-real-admin-password", true));

        assertThat(p.requireRealSecrets()).isTrue();
        assertThat(p.jwt().secret()).isEqualTo(REAL_JWT);
        assertThat(p.admin().email()).isEqualTo("admin@tomato.local");
    }

    @Test
    void withoutTheFlagPlaceholdersAreAllowedAndDefaultsApply() {
        Map<String, String> map = props(PLACEHOLDER_JWT, "change-me", false);
        map.remove("app.require-real-secrets");

        AppProperties p = bind(map);

        assertThat(p.requireRealSecrets()).isFalse();
        assertThat(p.jwt().ttl()).isEqualTo(Duration.ofHours(24));
        assertThat(p.webhook().tolerance()).isEqualTo(Duration.ofSeconds(300));
        assertThat(p.db().resetOnStart()).isTrue();
        assertThat(p.db().expectedName()).isEqualTo("tomato");
        assertThat(p.eval().enabled()).isFalse();
        assertThat(p.workers().enabled()).isTrue();
        assertThat(p.dispatch().offerTtl()).isEqualTo(Duration.ofSeconds(30));
        assertThat(p.dispatch().riderOffline()).isEqualTo(Duration.ofSeconds(60));
    }

    @Test
    void onlyTheProdProfileTurnsTheFlagOnAndTheBaseConfigPinsTheExpectedDbName() throws Exception {
        assertThat(yaml("application-prod.yml").getProperty("app.require-real-secrets")).isEqualTo(true);
        PropertySource<?> base = yaml("application.yml");
        assertThat(base.getProperty("app.require-real-secrets")).isNull();
        assertThat(base.getProperty("app.db.expected-name")).isEqualTo("tomato");
        if (new ClassPathResource("application-local.yml").exists()) {
            assertThat(yaml("application-local.yml").getProperty("app.require-real-secrets")).isNotEqualTo(true);
        }
    }

    private static PropertySource<?> yaml(String name) throws Exception {
        List<PropertySource<?>> sources = new YamlPropertySourceLoader().load(name, new ClassPathResource(name));
        assertThat(sources).as(name).hasSize(1);
        return sources.get(0);
    }
}
