package com.tomato.live.common.db;

import com.tomato.live.common.config.AppProperties;
import com.tomato.live.common.config.RedisKeys;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import javax.sql.DataSource;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.SmartInitializingSingleton;
import org.springframework.core.io.ClassPathResource;
import org.springframework.core.io.Resource;
import org.springframework.data.redis.connection.RedisConnection;
import org.springframework.data.redis.core.Cursor;
import org.springframework.data.redis.core.RedisCallback;
import org.springframework.data.redis.core.ScanOptions;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.init.DatabasePopulatorUtils;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Prepares the database on startup.
 * <ul>
 *   <li>{@code DB_RESET_ON_START=true}: check both targets are ours (see {@link #reset()}), then
 *       {@code DROP SCHEMA public CASCADE; CREATE SCHEMA public;}, apply {@code schema.sql}, seed the
 *       admin (one transaction), then Redis {@code FLUSHDB}.</li>
 *   <li>{@code false}: apply {@code schema.sql} idempotently and seed the admin only if missing.</li>
 * </ul>
 * Runs in {@link #afterSingletonsInstantiated()}, i.e. after all beans exist but before any
 * lifecycle component starts (web server, schedulers, Redis listeners), so no request or worker
 * can see a half-built schema. Beans must not touch the DB or Redis in {@code @PostConstruct}.
 * Plain JDBC on purpose: this is DDL, not entity work.
 */
@Component
public class DbResetRunner implements SmartInitializingSingleton {

    private static final Logger log = LoggerFactory.getLogger(DbResetRunner.class);
    private static final Resource SCHEMA = new ClassPathResource("schema.sql");
    /** The only tables schema.sql creates; a reset refuses a schema holding anything else. */
    static final List<String> OUR_TABLES =
            List.of("users", "restaurants", "riders", "orders", "order_events", "offers", "payment_events");
    private static final int MAX_REPORTED = 10;

    private final DataSource dataSource;
    private final JdbcClient jdbc;
    private final StringRedisTemplate redis;
    private final PasswordEncoder passwordEncoder;
    private final AppProperties properties;
    private final TransactionTemplate tx;

    public DbResetRunner(DataSource dataSource, JdbcClient jdbc, StringRedisTemplate redis,
                         PasswordEncoder passwordEncoder, AppProperties properties,
                         PlatformTransactionManager transactionManager) {
        this.dataSource = dataSource;
        this.jdbc = jdbc;
        this.redis = redis;
        this.passwordEncoder = passwordEncoder;
        this.properties = properties;
        this.tx = new TransactionTemplate(transactionManager);
    }

    @Override
    public void afterSingletonsInstantiated() {
        if (properties.db().resetOnStart()) {
            reset();
        } else {
            applySchema();
        }
    }

    /**
     * Drops everything, recreates the schema, seeds the admin and flushes the Redis database.
     * Before anything destructive it refuses (IllegalStateException, so startup fails) unless the
     * Postgres database is the expected one and holds only our tables, and Redis holds only keys with
     * our prefixes. This protects a developer's own Postgres / Redis if the app is pointed at them.
     */
    public void reset() {
        verifyPostgresIsOurs();
        verifyRedisIsOurs();
        long start = System.nanoTime();
        tx.executeWithoutResult(status -> {
            jdbc.sql("DROP SCHEMA IF EXISTS public CASCADE").update();
            jdbc.sql("CREATE SCHEMA public").update();
            runSchemaScript();
            seedAdmin();
        });
        redis.execute((RedisCallback<Void>) connection -> {
            flushDb(connection);
            return null;
        });
        log.info("event=db_reset schema=recreated redis=flushed admin_email={} took_ms={}",
                properties.admin().email(), (System.nanoTime() - start) / 1_000_000);
    }

    /** Applies schema.sql on top of whatever exists (all statements are IF NOT EXISTS). */
    public void applySchema() {
        boolean[] seeded = new boolean[1];
        tx.executeWithoutResult(status -> {
            runSchemaScript();
            seeded[0] = seedAdmin();
        });
        log.info("event=db_schema_applied reset=false admin_seeded={}", seeded[0]);
    }

    private void verifyPostgresIsOurs() {
        String expected = properties.db().expectedName();
        String database = jdbc.sql("SELECT current_database()").query(String.class).single();
        if (!database.equals(expected)) {
            throw refused("Postgres", "database is '" + database + "' but app.db.expected-name is '" + expected + "'");
        }
        List<String> foreign = jdbc.sql("""
                        SELECT c.relname FROM pg_class c JOIN pg_namespace n ON n.oid = c.relnamespace
                        WHERE n.nspname = 'public' AND c.relkind IN ('r', 'p', 'v', 'm', 'f')
                          AND c.relname NOT IN (:ours)
                        ORDER BY c.relname LIMIT :max
                        """)
                .param("ours", OUR_TABLES)
                .param("max", MAX_REPORTED)
                .query(String.class).list();
        if (!foreign.isEmpty()) {
            throw refused("Postgres", "schema public of database '" + database
                    + "' contains tables/views that are not Tomato Live's: " + foreign);
        }
    }

    private void verifyRedisIsOurs() {
        List<String> foreign = new ArrayList<>();
        try (Cursor<String> keys = redis.scan(ScanOptions.scanOptions().count(1000).build())) {
            while (keys.hasNext() && foreign.size() < MAX_REPORTED) {
                String key = keys.next();
                if (!RedisKeys.isOwned(key)) {
                    foreign.add(key);
                }
            }
        }
        if (!foreign.isEmpty()) {
            throw refused("Redis", "the database holds keys outside our prefixes "
                    + RedisKeys.OWNED_PREFIXES + ": " + foreign);
        }
    }

    private static IllegalStateException refused(String target, String reason) {
        return new IllegalStateException("DB_RESET_ON_START refused to wipe " + target + ": " + reason
                + ". Nothing was dropped or flushed. Point DB_URL / REDIS_HOST / REDIS_PORT at the project's "
                + "own containers (docker compose: 127.0.0.1:15432 and 127.0.0.1:16379), or start with "
                + "DB_RESET_ON_START=false.");
    }

    private void runSchemaScript() {
        var populator = new ResourceDatabasePopulator(SCHEMA);
        populator.setSqlScriptEncoding(StandardCharsets.UTF_8.name());
        populator.setContinueOnError(false);
        DatabasePopulatorUtils.execute(populator, dataSource);
    }

    /** Inserts the admin user if no user with that email exists. Returns true when a row was inserted. */
    private boolean seedAdmin() {
        int inserted = jdbc.sql("""
                        INSERT INTO users (role, name, email, password_hash)
                        SELECT 'ADMIN', 'Admin', :email, :hash
                        WHERE NOT EXISTS (SELECT 1 FROM users WHERE lower(email) = lower(:email))
                        ON CONFLICT DO NOTHING
                        """)
                .param("email", properties.admin().email())
                .param("hash", passwordEncoder.encode(properties.admin().password()))
                .update();
        return inserted > 0;
    }

    private static void flushDb(RedisConnection connection) {
        connection.serverCommands().flushDb();
    }
}
