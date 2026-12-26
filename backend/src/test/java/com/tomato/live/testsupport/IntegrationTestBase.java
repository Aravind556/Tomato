package com.tomato.live.testsupport;

import static org.assertj.core.api.Assertions.assertThat;

import com.tomato.live.common.config.RedisKeys;
import com.tomato.live.common.security.JwtService;
import com.tomato.live.common.security.Role;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.data.redis.core.RedisCallback;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.TestPropertySource;
import org.springframework.util.StreamUtils;
import org.springframework.web.client.RestClient;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.lifecycle.Startables;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.utility.DockerImageName;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Base class for every {@code *IT}: the real app on a random port against singleton Testcontainers
 * Postgres 16 and Redis 7 (started once per JVM, removed by Ryuk), plus a small HTTP client that
 * never throws on error statuses and token helpers.
 * <p>
 * The Spring context (and therefore the DB reset on start) is shared between test classes with the
 * same configuration, so tests must not assume empty tables unless they reset themselves.
 * Subclasses may override properties with their own {@code @TestPropertySource}.
 * <p>
 * Step 5: the dispatch workers are OFF in this shared context ({@code app.dispatch.enabled=false}; READY orders are
 * still enqueued, nobody consumes them), so tests of other components never see offers made to their riders or
 * dispatch events appended to their orders' timelines. Dispatch ITs extend {@code DispatchITBase}, which turns them
 * on in its own context and closes that context after each class.
 * <p>
 * Step 7: rate limits, surge and batching are off too, so load-shaped tests are not throttled, prices stay at 1.00 and
 * dispatch ranks by distance only. Their own ITs turn them on.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@TestPropertySource(properties = {
        "app.eval.enabled=true",
        "app.db.reset-on-start=true",
        "app.dispatch.enabled=false",
        "app.rate-limit.enabled=false",
        "app.surge.enabled=false",
        "app.batching.enabled=false",
        "app.support.llm.api-key=" // never a real LLM call from a test, whatever the shell exports
})
public abstract class IntegrationTestBase {

    public static final String ADMIN_EMAIL = "admin@test.local";
    public static final String ADMIN_PASSWORD = "admin-test-password";
    public static final String JWT_SECRET = "integration-test-jwt-secret-0123456789abcdef";
    /**
     * Deliberately NOT the grader/deployment secret ({@code whsec_aiopen_r2_test}): if production code ever
     * hard-coded that value instead of reading {@code app.webhook.secret}, every webhook IT would fail.
     */
    public static final String WEBHOOK_SECRET = "whsec_integration_tests_only_5d2e";

    protected static final PostgreSQLContainer POSTGRES = new PostgreSQLContainer(DockerImageName.parse("postgres:16"))
            .withDatabaseName("tomato")
            .withUsername("tomato")
            .withPassword("tomato")
            // Spring caches one app context per distinct test configuration (~6 today), each with its own
            // Hikari pool, plus raw lock connections in race tests: the default 100 runs out.
            .withCommand("postgres", "-c", "max_connections=300");

    @SuppressWarnings("resource")
    protected static final GenericContainer<?> REDIS = new GenericContainer<>(DockerImageName.parse("redis:7"))
            .withExposedPorts(6379);

    static {
        Startables.deepStart(POSTGRES, REDIS).join();
    }

    @DynamicPropertySource
    static void containerProperties(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", () -> {
            String url = POSTGRES.getJdbcUrl();
            return url + (url.contains("?") ? "&" : "?") + "reWriteBatchedInserts=true";
        });
        registry.add("spring.datasource.username", POSTGRES::getUsername);
        registry.add("spring.datasource.password", POSTGRES::getPassword);
        // cached contexts keep their pools open; idle ones should not hold 20 connections each
        registry.add("spring.datasource.hikari.minimum-idle", () -> 2);
        registry.add("spring.datasource.hikari.idle-timeout", () -> 10_000); // ms (Hikari binds a long, not a Duration)
        registry.add("spring.data.redis.host", REDIS::getHost);
        registry.add("spring.data.redis.port", () -> REDIS.getMappedPort(6379));
        registry.add("app.jwt.secret", () -> JWT_SECRET);
        registry.add("app.webhook.secret", () -> WEBHOOK_SECRET);
        registry.add("app.admin.email", () -> ADMIN_EMAIL);
        registry.add("app.admin.password", () -> ADMIN_PASSWORD);
    }

    @LocalServerPort
    protected int port;

    @Autowired
    protected JsonMapper jsonMapper;

    @Autowired
    protected JwtService jwtService;

    @Autowired
    protected JdbcClient jdbc;

    @Autowired
    protected StringRedisTemplate redis;

    private RestClient client;

    // ---------------------------------------------------------------- HTTP

    /** A response with the parsed JSON body ({@code null} when the body is empty or not JSON). */
    public record ApiResponse(int status, HttpHeaders headers, String raw, JsonNode body) {

        public JsonNode error() {
            return body == null ? null : body.get("error");
        }

        public String errorCode() {
            return error() == null ? null : error().get("code").asString();
        }
    }

    protected RestClient http() {
        if (client == null) {
            client = RestClient.builder()
                    .requestFactory(new JdkClientHttpRequestFactory())
                    .baseUrl("http://localhost:" + port)
                    .build();
        }
        return client;
    }

    protected ApiResponse get(String path, String token) {
        return request(HttpMethod.GET, path, token, null, Map.of());
    }

    protected ApiResponse post(String path, String token, String jsonBody) {
        return request(HttpMethod.POST, path, token, jsonBody, Map.of());
    }

    protected ApiResponse request(HttpMethod method, String path, String token, String body,
                                  Map<String, String> headers) {
        RestClient.RequestBodySpec spec = http().method(method).uri(path);
        if (token != null) {
            spec.header(HttpHeaders.AUTHORIZATION, "Bearer " + token);
        }
        headers.forEach(spec::header);
        if (body != null) {
            if (!headers.containsKey(HttpHeaders.CONTENT_TYPE)) {
                spec.contentType(MediaType.APPLICATION_JSON);
            }
            spec.body(body);
        }
        return spec.exchange((req, res) -> {
            String raw = StreamUtils.copyToString(res.getBody(), StandardCharsets.UTF_8);
            return new ApiResponse(res.getStatusCode().value(), res.getHeaders(), raw, parse(raw));
        });
    }

    private JsonNode parse(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        try {
            return jsonMapper.readTree(raw);
        } catch (RuntimeException e) {
            return null;
        }
    }

    protected String json(Object value) {
        return jsonMapper.writeValueAsString(value);
    }

    // ---------------------------------------------------------------- tokens

    protected String adminToken() {
        ApiResponse res = post("/api/auth/login", null,
                json(Map.of("email", ADMIN_EMAIL, "password", ADMIN_PASSWORD)));
        assertThat(res.status()).as("admin login: %s", res.raw()).isEqualTo(200);
        return res.body().get("token").asString();
    }

    protected String tokenFor(UUID id, Role role) {
        return jwtService.issue(id, role);
    }

    // ---------------------------------------------------------------- assertions

    /**
     * Asserts the single error envelope: exactly {"error":{"code","message","details","request_id"}},
     * the given status and code, and a request id equal to the X-Request-Id response header.
     */
    protected static void assertErrorEnvelope(ApiResponse res, int status, String code) {
        assertThat(res.status()).as("status, body=%s", res.raw()).isEqualTo(status);
        assertThat(res.body()).as("JSON body, raw=%s", res.raw()).isNotNull();
        assertThat(names(res.body())).containsExactly("error");
        JsonNode error = res.error();
        assertThat(names(error)).containsExactlyInAnyOrder("code", "message", "details", "request_id");
        assertThat(error.get("code").asString()).isEqualTo(code);
        assertThat(error.get("message").asString()).isNotBlank();
        assertThat(error.get("details").isObject()).isTrue();
        String requestId = error.get("request_id").asString();
        assertThat(requestId).isNotBlank();
        assertThat(res.headers().getFirst("X-Request-Id")).isEqualTo(requestId);
        assertThat(res.raw()).doesNotContain("Exception").doesNotContain("\tat ");
    }

    protected static Set<String> names(JsonNode node) {
        return node.propertyNames().stream().collect(Collectors.toCollection(LinkedHashSet::new));
    }

    // ---------------------------------------------------------------- fixtures (raw SQL)

    protected UUID insertUser(Role role) {
        UUID id = UUID.randomUUID();
        jdbc.sql("INSERT INTO users (id, role, name) VALUES (:id, :role, :name)")
                .param("id", id).param("role", role.name()).param("name", "Test " + role).update();
        return id;
    }

    /** Restaurant whose id equals its user id. */
    protected UUID insertRestaurant() {
        UUID id = insertUser(Role.RESTAURANT);
        jdbc.sql("""
                        INSERT INTO restaurants (id, user_id, name, lat, lng, prep_minutes)
                        VALUES (:id, :id, 'Test Restaurant', 12.97, 77.59, 15)
                        """)
                .param("id", id).update();
        return id;
    }

    /**
     * Rider whose id equals its user id, online in Postgres AND live in Redis ({@code riders:last_seen} = Redis
     * now; no GEO position, so dispatch searches never pick another test's fixture). Step 4 (D17): the presence
     * reconcile marks a rider that is online in Postgres but absent from {@code riders:last_seen} offline, so a
     * Postgres-only fixture would silently go offline under a test. It stays online for one offline window (60 s),
     * then the sweeper takes it offline like any silent rider. For "online in Postgres, unknown to Redis" use
     * {@code RidersITBase.newRider(true)}.
     */
    protected UUID insertRider(int capacity) {
        UUID id = insertUser(Role.RIDER);
        jdbc.sql("""
                        INSERT INTO riders (id, user_id, capacity, online, last_seen_at)
                        VALUES (:id, :id, :capacity, true, now())
                        """)
                .param("id", id).param("capacity", capacity).update();
        markLive(id);
        return id;
    }

    /** Puts the rider into {@code riders:last_seen} at the Redis server time (as a ping would; no GEO). */
    protected void markLive(UUID riderId) {
        long redisNow = redis.execute((RedisCallback<Long>) c -> c.serverCommands().time(TimeUnit.MILLISECONDS));
        redis.opsForZSet().add(RedisKeys.RIDERS_LAST_SEEN, riderId.toString(), redisNow);
    }

    protected UUID insertOrder(UUID customerId, UUID restaurantId, UUID riderId, String status, String idempotencyKey) {
        UUID id = UUID.randomUUID();
        jdbc.sql("""
                        INSERT INTO orders (id, customer_id, restaurant_id, rider_id, status, total,
                                            dropoff_lat, dropoff_lng, idempotency_key, request_hash)
                        VALUES (:id, :customer, :restaurant, :rider, :status, 100.00, 12.98, 77.60, :key, 'hash')
                        """)
                .param("id", id).param("customer", customerId).param("restaurant", restaurantId)
                .param("rider", riderId).param("status", status).param("key", idempotencyKey).update();
        return id;
    }

    protected UUID insertOffer(UUID orderId, UUID riderId, String status) {
        UUID id = UUID.randomUUID();
        jdbc.sql("""
                        INSERT INTO offers (id, order_id, rider_id, status, distance_m, expires_at)
                        VALUES (:id, :order, :rider, :status, 500, now() + interval '30 seconds')
                        """)
                .param("id", id).param("order", orderId).param("rider", riderId).param("status", status).update();
        return id;
    }
}
