package com.tomato.live.orders;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.awaitility.Awaitility.await;

import com.tomato.live.common.config.AppProperties;
import com.zaxxer.hikari.HikariDataSource;
import com.zaxxer.hikari.HikariPoolMXBean;
import java.lang.reflect.Field;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.SQLTransientConnectionException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import javax.sql.DataSource;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import tools.jackson.databind.JsonNode;

/**
 * CONTEXT.md D14 end to end through a really exhausted Hikari pool of the SHARED test context (no extra
 * context, no extra pool): the test thread takes every pooled connection, so the app's requests time out on
 * acquisition exactly as in production. Proves what the unit tests can only assume: the real
 * Spring/Hibernate/Hikari exception chain carries {@link SQLTransientConnectionException}, the controller's
 * {@code DbRetry} retries create / status change and still writes exactly once, reads fail after ONE attempt
 * with 503 + {@code Retry-After: 1}, and {@code /api/admin/metrics} stays usable during the incident.
 * <p>
 * Speed: the per-acquisition wait is lowered from 5 s to Hikari's floor (250 ms) for the duration of a test and
 * restored afterwards. Hikari copies {@code connectionTimeout} from its config into the pool only every 30 s
 * (house keeper), so the pool field is also set directly (test-only reflection; fails loudly if HikariCP
 * internals change). Retry progress is observed through DbRetry's WARN lines filtered by the request id the
 * test sends (deterministic, no fixed sleeps).
 */
@ExtendWith(OutputCaptureExtension.class)
class OrderPoolExhaustionIT extends OrdersITBase {

    /** Hikari rejects anything below 250 ms. */
    private static final long SQUEEZED_ACQUIRE_TIMEOUT_MS = 250;

    @Autowired
    private DataSource dataSource;

    @Autowired
    private AppProperties appProperties;

    private HikariDataSource hikari;
    private long originalAcquireTimeoutMs;
    private final List<Connection> held = new ArrayList<>();
    private ExecutorService executor;

    @BeforeEach
    void setUp() throws SQLException {
        hikari = dataSource.unwrap(HikariDataSource.class);
        originalAcquireTimeoutMs = hikari.getConnectionTimeout();
        executor = Executors.newCachedThreadPool();
    }

    @AfterEach
    void tearDown() {
        releasePool();
        setAcquireTimeout(originalAcquireTimeoutMs);
        executor.shutdownNow();
    }

    // ------------------------------------------------------------------ tests

    @Test
    void createWaitingOnAnExhaustedPoolIsRetriedAndCreatesExactlyOneOrder(CapturedOutput output) throws Exception {
        Actors a = actors();
        String key = "pool-" + UUID.randomUUID();
        String body = createBody(a);
        String rid = requestId("create");

        exhaustPool();
        Future<ApiResponse> inFlight = executor.submit(() -> create(a.customerToken(), key, body, rid));
        awaitLog(output, rid, "event=db_retry op=order_create attempt=1 ", inFlight);
        releasePool();
        ApiResponse res = inFlight.get(20, TimeUnit.SECONDS);

        assertThat(res.status()).as(res.raw()).isEqualTo(201);
        assertThat(res.headers().getFirst("Idempotent-Replayed")).isNull();
        UUID id = UUID.fromString(res.body().get("id").asString());
        // exactly one order and one ORDER_PLACED, although the service method ran more than once
        assertThat(ordersWithKey(a.customer(), key)).isEqualTo(1);
        assertThat(orderCount(a.customer())).isEqualTo(1);
        assertThat(eventCount(id, "ORDER_PLACED")).isEqualTo(1);
        assertThat(eventCount(id, "ORDER_CREATE_REPLAYED")).isZero();
        assertThat(logLines(output, rid)).noneMatch(l -> l.contains("event=db_retry_exhausted"))
                .noneMatch(l -> l.contains("event=db_pool_exhausted"));

        // the retried create is an ordinary order: the same key and body replay it
        ApiResponse replay = createOrder(a.customerToken(), key, body);
        assertThat(replay.status()).as(replay.raw()).isEqualTo(200);
        assertThat(replay.headers().getFirst("Idempotent-Replayed")).isEqualTo("true");
        assertThat(replay.body().get("id").asString()).isEqualTo(id.toString());
        assertThat(ordersWithKey(a.customer(), key)).isEqualTo(1);
    }

    @Test
    void createThatNeverGetsAConnectionIs503AfterEveryAttemptAndWritesNothing(CapturedOutput output) {
        Actors a = actors();
        String key = "pool-" + UUID.randomUUID();
        String body = createBody(a);
        String rid = requestId("exhausted");
        int maxAttempts = appProperties.db().criticalRetry().maxAttempts();

        exhaustPool();
        ApiResponse res = create(a.customerToken(), key, body, rid);
        releasePool();

        assertErrorEnvelope(res, 503, "SERVICE_UNAVAILABLE");
        assertThat(res.headers().getFirst(HttpHeaders.RETRY_AFTER)).isEqualTo("1");
        assertThat(res.error().get("details").isEmpty()).isTrue();
        assertThat(res.raw()).doesNotContain("Hikari", "JDBC", "Connection is not available");
        List<String> lines = logLines(output, rid);
        for (int attempt = 1; attempt < maxAttempts; attempt++) {
            String retry = "event=db_retry op=order_create attempt=" + attempt + " ";
            assertThat(lines).as(retry).filteredOn(l -> l.contains(retry)).hasSize(1);
        }
        assertThat(lines).filteredOn(l -> l.contains("event=db_retry op=")).hasSize(maxAttempts - 1);
        assertThat(lines).filteredOn(l -> l.contains("event=db_retry_exhausted op=order_create attempts=" + maxAttempts))
                .hasSize(1);
        assertThat(lines).filteredOn(l -> l.contains("event=db_pool_exhausted path=/api/orders ")).hasSize(1);

        // nothing was written, so the same key later is a first create (201), not a replay
        assertThat(ordersWithKey(a.customer(), key)).isZero();
        assertThat(orderCount(a.customer())).isZero();
        ApiResponse later = createOrder(a.customerToken(), key, body);
        assertThat(later.status()).as(later.raw()).isEqualTo(201);
        assertThat(later.headers().getFirst("Idempotent-Replayed")).isNull();
        assertThat(ordersWithKey(a.customer(), key)).isEqualTo(1);
    }

    @Test
    void statusChangeWaitingOnAnExhaustedPoolIsRetriedAndChangesExactlyOnce(CapturedOutput output) throws Exception {
        Actors a = actors();
        UUID id = placeOrder(a);
        String rid = requestId("status");

        exhaustPool();
        Future<ApiResponse> inFlight = executor.submit(() -> request(HttpMethod.POST, "/api/orders/" + id + "/status",
                a.customerToken(), "{\"status\":\"CANCELLED\",\"reason\":\"pool test\"}", Map.of("X-Request-Id", rid)));
        awaitLog(output, rid, "event=db_retry op=order_status_change attempt=1 ", inFlight);
        releasePool();
        ApiResponse res = inFlight.get(20, TimeUnit.SECONDS);

        assertThat(res.status()).as(res.raw()).isEqualTo(200);
        assertThat(res.body().get("status").asString()).isEqualTo("CANCELLED");
        assertThat(dbStatus(id)).isEqualTo("CANCELLED");
        assertThat(eventCount(id, "STATUS_CHANGED")).isEqualTo(1);
        assertThat(logLines(output, rid)).noneMatch(l -> l.contains("event=db_retry_exhausted"));
    }

    @Test
    void readOnAnExhaustedPoolIs503AfterOneAttemptAndRecovers(CapturedOutput output) {
        Actors a = actors();
        UUID id = placeOrder(a);
        String rid = requestId("read");

        exhaustPool();
        ApiResponse res = request(HttpMethod.GET, "/api/orders/" + id, a.customerToken(), null,
                Map.of("X-Request-Id", rid));
        releasePool();

        assertErrorEnvelope(res, 503, "SERVICE_UNAVAILABLE");
        assertThat(res.headers().getFirst(HttpHeaders.RETRY_AFTER)).isEqualTo("1");
        List<String> lines = logLines(output, rid);
        assertThat(lines).noneMatch(l -> l.contains("event=db_retry"));
        assertThat(lines).filteredOn(l -> l.contains("event=db_pool_exhausted path=/api/orders/" + id)).hasSize(1);

        ApiResponse after = get("/api/orders/" + id, a.customerToken());
        assertThat(after.status()).as(after.raw()).isEqualTo(200);
        assertThat(after.body().get("status").asString()).isEqualTo("PLACED");
    }

    @Test
    void adminMetricsStayAvailableDuringExhaustionAndShowTheWaitingRequest(CapturedOutput output) throws Exception {
        String admin = adminToken(); // login needs the DB: before the pool is taken
        Actors a = actors();
        String key = "pool-" + UUID.randomUUID();
        int max = hikari.getMaximumPoolSize();

        exhaustPool();
        JsonNode idle = metrics(admin);
        assertThat(idle.get("active").asInt()).isEqualTo(max);
        assertThat(idle.get("total").asInt()).isEqualTo(max);
        assertThat(idle.get("idle").asInt()).isZero();
        assertThat(idle.get("max").asInt()).isEqualTo(max);

        Future<ApiResponse> inFlight = executor.submit(() ->
                create(a.customerToken(), key, createBody(a), requestId("metrics")));
        await().atMost(Duration.ofSeconds(10)).pollInterval(Duration.ofMillis(10)).until(() -> {
            if (inFlight.isDone()) {
                throw new AssertionError("create finished before it was seen waiting: " + inFlight.get().raw());
            }
            return metrics(admin).get("pending").asInt() >= 1;
        });
        releasePool();

        assertThat(inFlight.get(20, TimeUnit.SECONDS).status()).isEqualTo(201);
        assertThat(ordersWithKey(a.customer(), key)).isEqualTo(1);
        JsonNode recovered = metrics(admin);
        assertThat(recovered.get("pending").asInt()).isZero();
        assertThat(recovered.get("active").asInt()).isLessThan(max);
    }

    // ------------------------------------------------------------------ pool control

    /** Takes every pooled connection (app requests now wait) and lowers the per-acquisition wait to 250 ms. */
    private void exhaustPool() {
        int max = hikari.getMaximumPoolSize();
        try {
            while (held.size() < max) {
                held.add(hikari.getConnection()); // normal 5 s wait: lets Hikari open new connections
            }
        } catch (SQLException e) {
            throw new AssertionError("could not take the whole pool", e);
        }
        setAcquireTimeout(SQUEEZED_ACQUIRE_TIMEOUT_MS);
        assertThat(pool().getActiveConnections()).isEqualTo(max);

        // harness self-check: an acquisition now fails fast, with the exact type DbRetry and the 503 mapping key on
        long start = System.nanoTime();
        // a connection obtained by mistake goes into `held`, so @AfterEach returns it instead of leaking it
        // from the shared context's pool (which would break every later test class)
        assertThatThrownBy(() -> held.add(hikari.getConnection()))
                .isInstanceOf(SQLTransientConnectionException.class);
        assertThat(Duration.ofNanos(System.nanoTime() - start)).isLessThan(Duration.ofSeconds(3));
    }

    private void releasePool() {
        for (Connection c : held) {
            try {
                c.close();
            } catch (SQLException ignored) {
                // returned to the pool or evicted either way
            }
        }
        held.clear();
    }

    private void setAcquireTimeout(long ms) {
        hikari.setConnectionTimeout(ms); // config (HikariConfigMXBean, allowed at runtime)
        try {
            Field f = Class.forName("com.zaxxer.hikari.pool.PoolBase").getDeclaredField("connectionTimeout");
            f.setAccessible(true);
            f.setLong(hikari.getHikariPoolMXBean(), ms); // the pool's copy, otherwise refreshed only every 30 s
        } catch (ReflectiveOperationException e) {
            throw new AssertionError("HikariCP internals changed: cannot apply connectionTimeout immediately", e);
        }
    }

    private HikariPoolMXBean pool() {
        return hikari.getHikariPoolMXBean();
    }

    // ------------------------------------------------------------------ helpers

    private static String createBody(Actors a) {
        return "{\"restaurant_id\":\"" + a.restaurant() + "\",\"items\":[{\"name\":\"Thali\",\"qty\":2}],"
                + "\"delivery\":{\"lat\":12.98,\"lng\":77.60}}";
    }

    private static String requestId(String what) {
        return "pool-" + what + "-" + UUID.randomUUID().toString().substring(0, 8);
    }

    private ApiResponse create(String token, String key, String body, String rid) {
        return request(HttpMethod.POST, "/api/orders", token, body, Map.of("Idempotency-Key", key, "X-Request-Id", rid));
    }

    private JsonNode metrics(String adminToken) {
        ApiResponse res = get("/api/admin/metrics", adminToken);
        assertThat(res.status()).as(res.raw()).isEqualTo(200);
        return res.body().get("db_pool");
    }

    private int ordersWithKey(UUID customer, String key) {
        return jdbc.sql("SELECT count(*) FROM orders WHERE customer_id = :c AND idempotency_key = :k")
                .param("c", customer).param("k", key).query(Integer.class).single();
    }

    /** Log lines written while handling the request with this id (the MDC puts it in every line). */
    private static List<String> logLines(CapturedOutput output, String rid) {
        String tag = "request_id=" + rid + "]";
        return Arrays.stream(output.getAll().split("\\R")).filter(l -> l.contains(tag)).toList();
    }

    private static void awaitLog(CapturedOutput output, String rid, String fragment, Future<?> inFlight) {
        await().atMost(Duration.ofSeconds(10)).pollInterval(Duration.ofMillis(10)).until(() -> {
            if (inFlight.isDone()) {
                throw new AssertionError("request finished before '" + fragment.trim() + "' was logged: "
                        + inFlight.get());
            }
            return logLines(output, rid).stream().anyMatch(l -> l.contains(fragment));
        });
    }
}
