package com.tomato.live.common.db;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.tomato.live.common.config.AppProperties;
import com.tomato.live.common.config.RedisKeys;
import com.tomato.live.common.security.Role;
import com.tomato.live.testsupport.IntegrationTestBase;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import javax.sql.DataSource;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.geo.Point;
import org.springframework.data.redis.core.RedisCallback;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.transaction.PlatformTransactionManager;

class DbResetRunnerIT extends IntegrationTestBase {

    private static final List<String> TABLES =
            List.of("users", "restaurants", "riders", "orders", "order_events", "offers", "payment_events");

    @Autowired
    DbResetRunner runner;

    @Autowired
    PasswordEncoder passwordEncoder;

    @Autowired
    AppProperties properties;

    @Autowired
    DataSource dataSource;

    @Autowired
    PlatformTransactionManager transactionManager;

    @AfterEach
    void leaveCleanState() {
        runner.reset();
    }

    private long count(String table) {
        return jdbc.sql("SELECT count(*) FROM " + table).query(Long.class).single();
    }

    private long redisDbSize() {
        return redis.execute((RedisCallback<Long>) c -> c.serverCommands().dbSize());
    }

    @Test
    void resetLeavesCleanSchemaWithOnlyTheAdminAndEmptyRedis() {
        UUID restaurant = insertRestaurant();
        UUID rider = insertRider(2);
        insertOrder(insertUser(Role.CUSTOMER), restaurant, rider, "PLACED", "k1");
        redis.opsForValue().set(RedisKeys.rateLimit("leftover", "1"), "x");
        redis.opsForGeo().add(RedisKeys.RIDERS_GEO, new Point(77.59, 12.97), rider.toString());

        runner.reset();

        for (String table : TABLES) {
            assertThat(jdbc.sql("SELECT to_regclass(:t) IS NOT NULL").param("t", "public." + table)
                    .query(Boolean.class).single()).as(table).isTrue();
            assertThat(count(table)).as(table).isEqualTo(table.equals("users") ? 1 : 0);
        }
        var admin = jdbc.sql("SELECT role, email, password_hash FROM users").query().singleRow();
        assertThat(admin.get("role")).isEqualTo("ADMIN");
        assertThat(admin.get("email")).isEqualTo(ADMIN_EMAIL);
        assertThat(passwordEncoder.matches(ADMIN_PASSWORD, (String) admin.get("password_hash"))).isTrue();
        assertThat(redisDbSize()).isZero();
        assertThat(post("/api/auth/login", null,
                json(Map.of("email", ADMIN_EMAIL, "password", ADMIN_PASSWORD))).status()).isEqualTo(200);
    }

    @Test
    void applySchemaIsIdempotentKeepsDataAndDoesNotDuplicateAdmin() {
        UUID customer = insertUser(Role.CUSTOMER);
        String kept = RedisKeys.rateLimit("kept", "1");
        redis.opsForValue().set(kept, "x");

        runner.applySchema();
        runner.applySchema();

        assertThat(jdbc.sql("SELECT count(*) FROM users WHERE id = :id").param("id", customer)
                .query(Long.class).single()).isEqualTo(1L);
        assertThat(jdbc.sql("SELECT count(*) FROM users WHERE role = 'ADMIN'").query(Long.class).single())
                .isEqualTo(1L);
        assertThat(redis.opsForValue().get(kept)).isEqualTo("x");
    }

    @Test
    void applySchemaSeedsAdminWhenMissing() {
        jdbc.sql("DELETE FROM users WHERE role = 'ADMIN'").update();

        runner.applySchema();

        assertThat(jdbc.sql("SELECT count(*) FROM users WHERE role = 'ADMIN' AND email = :e")
                .param("e", ADMIN_EMAIL).query(Long.class).single()).isEqualTo(1L);
    }

    @Test
    void requiredConstraintsAndIndexesExist() {
        List<String> indexes = jdbc.sql("SELECT indexname FROM pg_indexes WHERE schemaname = 'public'")
                .query(String.class).list();
        assertThat(indexes).contains("offers_one_pending_per_order_uq", "offers_one_accepted_per_order_uq",
                "offers_status_expires_idx", "orders_customer_idempotency_uq", "payment_events_pkey",
                "orders_customer_idx", "orders_restaurant_idx", "orders_status_idx", "offers_rider_status_idx",
                "order_events_order_idx");
        List<String> constraints = jdbc.sql("""
                        SELECT conname FROM pg_constraint c JOIN pg_namespace n ON n.oid = c.connamespace
                        WHERE n.nspname = 'public'
                        """).query(String.class).list();
        assertThat(constraints).contains("riders_capacity_chk", "orders_customer_idempotency_uq",
                "orders_status_chk", "orders_payment_status_chk", "offers_status_chk", "users_role_chk");
    }

    // ---------------------------------------------------------------- guard: never wipe a foreign target

    @Test
    void resetRefusesAPostgresSchemaWithAForeignTableAndTouchesNothing() {
        UUID customer = insertUser(Role.CUSTOMER);
        String ourKey = RedisKeys.rateLimit("guard", "1");
        redis.opsForValue().set(ourKey, "x");
        jdbc.sql("CREATE TABLE public.someone_elses_table (id int)").update();
        try {
            assertThatThrownBy(runner::reset)
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("refused to wipe Postgres")
                    .hasMessageContaining("someone_elses_table");

            assertThat(tableExists("someone_elses_table")).isTrue();
            assertThat(jdbc.sql("SELECT count(*) FROM users WHERE id = :id").param("id", customer)
                    .query(Long.class).single()).isEqualTo(1L);
            assertThat(redis.opsForValue().get(ourKey)).isEqualTo("x");
        } finally {
            jdbc.sql("DROP TABLE IF EXISTS public.someone_elses_table").update();
        }
        assertThat(tableExists("someone_elses_table")).isFalse();
    }

    @Test
    void resetRefusesARedisWithAForeignKeyAndTouchesNothing() {
        UUID customer = insertUser(Role.CUSTOMER);
        String foreignKey = "someone:elses:key";
        String ourKey = RedisKeys.rateLimit("guard", "2");
        redis.opsForValue().set(foreignKey, "theirs");
        redis.opsForValue().set(ourKey, "x");
        try {
            assertThatThrownBy(runner::reset)
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("refused to wipe Redis")
                    .hasMessageContaining(foreignKey);

            // Checked before anything destructive: Postgres and Redis are both untouched.
            assertThat(jdbc.sql("SELECT count(*) FROM users WHERE id = :id").param("id", customer)
                    .query(Long.class).single()).isEqualTo(1L);
            assertThat(redis.opsForValue().get(foreignKey)).isEqualTo("theirs");
            assertThat(redis.opsForValue().get(ourKey)).isEqualTo("x");
        } finally {
            redis.delete(foreignKey);
        }
        assertThat(redis.hasKey(foreignKey)).isFalse();
    }

    @Test
    void resetRefusesADatabaseWithAnotherNameAndTouchesNothing() {
        UUID customer = insertUser(Role.CUSTOMER);
        AppProperties otherDb = new AppProperties(properties.jwt(), properties.webhook(), properties.eval(),
                new AppProperties.Db(true, "not_tomato", properties.db().criticalRetry()), properties.admin(), properties.dispatch(),
                properties.workers(), properties.riders(), properties.redisBreaker(), properties.tracking(),
                properties.rateLimit(), properties.surge(), properties.batching(), properties.support(),
                properties.requireRealSecrets());
        DbResetRunner guarded = new DbResetRunner(dataSource, jdbc, redis, passwordEncoder, otherDb,
                transactionManager);

        assertThatThrownBy(guarded::reset)
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("refused to wipe Postgres")
                .hasMessageContaining("not_tomato");
        assertThat(jdbc.sql("SELECT count(*) FROM users WHERE id = :id").param("id", customer)
                .query(Long.class).single()).isEqualTo(1L);
    }

    private boolean tableExists(String table) {
        return jdbc.sql("SELECT to_regclass(:t) IS NOT NULL").param("t", "public." + table)
                .query(Boolean.class).single();
    }
}
