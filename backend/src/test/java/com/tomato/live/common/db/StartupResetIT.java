package com.tomato.live.common.db;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.tomato.live.TomatoLiveApplication;
import com.tomato.live.common.config.RedisKeys;
import com.tomato.live.common.security.Role;
import com.tomato.live.testsupport.IntegrationTestBase;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.stream.Stream;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.context.ApplicationContextInitializer;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.data.geo.Point;
import org.springframework.data.redis.core.RedisCallback;
import org.springframework.security.crypto.password.PasswordEncoder;

/**
 * DB_RESET_ON_START through the real startup path (not by calling the runner directly): a second
 * application instance is booted against the same Postgres/Redis containers with the flag on or off,
 * the way a restart on the box would behave.
 */
class StartupResetIT extends IntegrationTestBase {

    @Autowired
    DbResetRunner runner;

    @Autowired
    PasswordEncoder passwordEncoder;

    @AfterEach
    void leaveCleanState() {
        runner.reset();
    }

    /**
     * Settings are passed as command-line arguments on purpose: they outrank application.yml and env
     * vars (SpringApplicationBuilder#properties would only be *defaults*, overridden by an env var such
     * as DB_URL / REDIS_PORT that may point at a developer's real Postgres and Redis).
     * <p>
     * The guard runs as an initializer, i.e. after the environment is prepared but before any bean
     * exists, so it checks the child's targets before DbResetRunner could touch anything. Workers are
     * disabled so the child never starts schedulers or stream consumers against the shared containers.
     */
    private ConfigurableApplicationContext boot(boolean resetOnStart, String adminPassword, String... extraArgs) {
        String url = POSTGRES.getJdbcUrl();
        String jdbcUrl = url + (url.contains("?") ? "&" : "?") + "reWriteBatchedInserts=true";
        String redisPort = String.valueOf(REDIS.getMappedPort(6379));
        ApplicationContextInitializer<ConfigurableApplicationContext> targetsAreTheTestContainers = context -> {
            var env = context.getEnvironment();
            assertThat(env.getProperty("spring.datasource.url")).isEqualTo(jdbcUrl);
            assertThat(env.getProperty("spring.data.redis.host")).isEqualTo(REDIS.getHost());
            assertThat(env.getProperty("spring.data.redis.port")).isEqualTo(redisPort);
            assertThat(env.getProperty("app.workers.enabled")).isEqualTo("false");
        };
        List<String> args = new ArrayList<>(List.of(
                        "--server.port=0",
                        "--spring.datasource.url=" + jdbcUrl,
                        "--spring.datasource.username=" + POSTGRES.getUsername(),
                        "--spring.datasource.password=" + POSTGRES.getPassword(),
                        "--spring.datasource.hikari.maximum-pool-size=2",
                        "--spring.data.redis.host=" + REDIS.getHost(),
                        "--spring.data.redis.port=" + redisPort,
                        "--app.jwt.secret=" + JWT_SECRET,
                        "--app.webhook.secret=" + WEBHOOK_SECRET,
                        "--app.admin.email=" + ADMIN_EMAIL,
                        "--app.admin.password=" + adminPassword,
                        "--app.eval.enabled=false",
                        "--app.workers.enabled=false",
                        "--app.db.reset-on-start=" + resetOnStart));
        args.addAll(List.of(extraArgs));
        return new SpringApplicationBuilder(TomatoLiveApplication.class)
                .initializers(targetsAreTheTestContainers)
                .run(args.toArray(String[]::new));
    }

    private long count(String sql) {
        return jdbc.sql(sql).query(Long.class).single();
    }

    @Test
    void startWithResetOffKeepsDataAndRedisAndDoesNotTouchTheExistingAdmin() {
        UUID restaurant = insertRestaurant();
        UUID rider = insertRider(2);
        UUID order = insertOrder(insertUser(Role.CUSTOMER), restaurant, null, "READY", "survivor");
        redis.opsForGeo().add(RedisKeys.RIDERS_GEO, new Point(77.59, 12.97), rider.toString());
        String adminHashBefore = jdbc.sql("SELECT password_hash FROM users WHERE role = 'ADMIN'")
                .query(String.class).single();

        try (var ignored = boot(false, "a-different-password")) {
            assertThat(count("SELECT count(*) FROM orders WHERE id = '" + order + "'")).isEqualTo(1);
            assertThat(count("SELECT count(*) FROM riders WHERE id = '" + rider + "'")).isEqualTo(1);
            assertThat(redis.opsForGeo().position(RedisKeys.RIDERS_GEO, rider.toString())).doesNotContainNull();
            assertThat(count("SELECT count(*) FROM users WHERE role = 'ADMIN'")).isEqualTo(1);
            // Existing admin is left as it is (no silent password rotation on restart).
            assertThat(jdbc.sql("SELECT password_hash FROM users WHERE role = 'ADMIN'").query(String.class).single())
                    .isEqualTo(adminHashBefore);
        }
    }

    @Test
    void startWithResetOffSeedsTheAdminWhenMissing() {
        jdbc.sql("DELETE FROM users WHERE role = 'ADMIN'").update();

        try (var ignored = boot(false, ADMIN_PASSWORD)) {
            String hash = jdbc.sql("SELECT password_hash FROM users WHERE role = 'ADMIN' AND email = :e")
                    .param("e", ADMIN_EMAIL).query(String.class).single();
            assertThat(passwordEncoder.matches(ADMIN_PASSWORD, hash)).isTrue();
        }
    }

    @Test
    void startWithResetOnWipesEveryTableFlushesRedisAndSeedsOnlyTheAdmin() {
        UUID restaurant = insertRestaurant();
        UUID rider = insertRider(2);
        UUID order = insertOrder(insertUser(Role.CUSTOMER), restaurant, rider, "READY", "doomed");
        insertOffer(order, rider, "ACCEPTED");
        jdbc.sql("INSERT INTO payment_events (event_id, type, outcome) VALUES ('evt_doomed', 'payment.succeeded', 'X')")
                .update();
        // A key with one of our prefixes (a foreign key would make the reset refuse, see DbResetRunnerIT).
        redis.opsForValue().set(RedisKeys.rateLimit("leftover", "1"), "x");
        redis.opsForSet().add(RedisKeys.riderOrders(rider), order.toString());

        try (var ignored = boot(true, ADMIN_PASSWORD)) {
            for (String table : new String[] {"restaurants", "riders", "orders", "order_events", "offers",
                    "payment_events"}) {
                assertThat(count("SELECT count(*) FROM " + table)).as(table).isZero();
            }
            assertThat(count("SELECT count(*) FROM users")).isEqualTo(1);
            assertThat(count("SELECT count(*) FROM users WHERE role = 'ADMIN'")).isEqualTo(1);
            assertThat(redis.execute((RedisCallback<Long>) c -> c.serverCommands().dbSize())).isZero();
        }
        // The seeded admin can log in through the (still running) test app.
        assertThat(post("/api/auth/login", null, json(Map.of("email", ADMIN_EMAIL, "password", ADMIN_PASSWORD)))
                .status()).isEqualTo(200);
    }

    // ---------------------------------------------------------------- guard: startup fails, nothing wiped

    /** The guard's IllegalStateException, wherever Spring wrapped it during refresh. */
    private static IllegalStateException refusal(Throwable thrown) {
        return Stream.iterate(thrown, Objects::nonNull, Throwable::getCause)
                .filter(t -> t instanceof IllegalStateException && t.getMessage() != null
                        && t.getMessage().contains("refused to wipe"))
                .map(IllegalStateException.class::cast)
                .findFirst()
                .orElseThrow(() -> new AssertionError("startup failed without the reset refusal", thrown));
    }

    @Test
    void startWithResetOnAgainstARedisHoldingAForeignKeyFailsStartupClearlyAndWipesNothing() {
        UUID customer = insertUser(Role.CUSTOMER);
        String foreignKey = "someone:elses:session";
        String ourKey = RedisKeys.rateLimit("startup-guard", "1");
        redis.opsForValue().set(foreignKey, "theirs");
        redis.opsForValue().set(ourKey, "x");
        try {
            assertThatThrownBy(() -> boot(true, ADMIN_PASSWORD).close())
                    .satisfies(t -> assertThat(refusal(t))
                            .hasMessageContaining("refused to wipe Redis")
                            .hasMessageContaining(foreignKey)
                            .hasMessageContaining("Nothing was dropped or flushed")
                            .hasMessageContaining("DB_RESET_ON_START=false"));

            assertThat(count("SELECT count(*) FROM users WHERE id = '" + customer + "'")).isEqualTo(1);
            assertThat(redis.opsForValue().get(foreignKey)).isEqualTo("theirs");
            assertThat(redis.opsForValue().get(ourKey)).isEqualTo("x");
        } finally {
            redis.delete(foreignKey);
        }
        // The test app is still healthy after the failed child boot.
        assertThat(get("/actuator/health", null).status()).isEqualTo(200);
    }

    @Test
    void startWithResetOnAgainstAnotherDatabaseNameFailsStartupClearlyAndWipesNothing() {
        UUID customer = insertUser(Role.CUSTOMER);
        String ourKey = RedisKeys.rateLimit("startup-guard", "2");
        redis.opsForValue().set(ourKey, "x");

        assertThatThrownBy(() -> boot(true, ADMIN_PASSWORD, "--app.db.expected-name=someone_elses_db").close())
                .satisfies(t -> assertThat(refusal(t))
                        .hasMessageContaining("refused to wipe Postgres")
                        .hasMessageContaining("someone_elses_db")
                        .hasMessageContaining("'tomato'"));

        assertThat(count("SELECT count(*) FROM users WHERE id = '" + customer + "'")).isEqualTo(1);
        assertThat(redis.opsForValue().get(ourKey)).isEqualTo("x");
    }

    @Test
    void startWithResetOnAgainstASchemaWithAForeignTableFailsStartupClearlyAndWipesNothing() {
        UUID customer = insertUser(Role.CUSTOMER);
        jdbc.sql("CREATE TABLE public.someone_elses_startup_table (id int)").update();
        try {
            assertThatThrownBy(() -> boot(true, ADMIN_PASSWORD).close())
                    .satisfies(t -> assertThat(refusal(t))
                            .hasMessageContaining("refused to wipe Postgres")
                            .hasMessageContaining("someone_elses_startup_table"));

            assertThat(count("SELECT count(*) FROM users WHERE id = '" + customer + "'")).isEqualTo(1);
            assertThat(jdbc.sql("SELECT to_regclass('public.someone_elses_startup_table') IS NOT NULL")
                    .query(Boolean.class).single()).isTrue();
        } finally {
            jdbc.sql("DROP TABLE IF EXISTS public.someone_elses_startup_table").update();
        }
    }
}
