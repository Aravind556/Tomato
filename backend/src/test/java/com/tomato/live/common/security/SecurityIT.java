package com.tomato.live.common.security;

import static org.assertj.core.api.Assertions.assertThat;

import com.tomato.live.common.config.AppProperties;
import com.tomato.live.testsupport.IntegrationTestBase;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpMethod;
import org.springframework.security.oauth2.jose.jws.MacAlgorithm;
import org.springframework.security.oauth2.jwt.JwsHeader;
import org.springframework.security.oauth2.jwt.JwtClaimsSet;
import org.springframework.security.oauth2.jwt.JwtEncoderParameters;

class SecurityIT extends IntegrationTestBase {

    private static final String ADMIN_ROUTE = "/api/admin/invariants";

    @Test
    void noTokenIs401Envelope() {
        ApiResponse res = get(ADMIN_ROUTE, null);

        assertErrorEnvelope(res, 401, "UNAUTHENTICATED");
        assertThat(res.headers().getFirst("WWW-Authenticate")).startsWith("Bearer");
    }

    @Test
    void garbageForgedExpiredAndBadClaimTokensAre401() {
        assertErrorEnvelope(get(ADMIN_ROUTE, "not-a-jwt"), 401, "UNAUTHENTICATED");

        AppProperties.Jwt otherSecret = new AppProperties.Jwt("some-other-secret-0123456789abcdefghijkl", Duration.ofHours(1));
        String forged = new JwtService(JwtService.encoder(otherSecret), otherSecret, Clock.systemUTC())
                .issue(UUID.randomUUID(), Role.ADMIN);
        assertErrorEnvelope(get(ADMIN_ROUTE, forged), 401, "UNAUTHENTICATED");

        AppProperties.Jwt ours = new AppProperties.Jwt(JWT_SECRET, Duration.ofHours(1));
        Clock past = Clock.fixed(Instant.now().minus(Duration.ofHours(3)), ZoneOffset.UTC);
        String expired = new JwtService(JwtService.encoder(ours), ours, past).issue(UUID.randomUUID(), Role.ADMIN);
        assertErrorEnvelope(get(ADMIN_ROUTE, expired), 401, "UNAUTHENTICATED");

        Instant now = Instant.now();
        String badRole = JwtService.encoder(ours).encode(JwtEncoderParameters.from(
                JwsHeader.with(MacAlgorithm.HS256).build(),
                JwtClaimsSet.builder().issuer(JwtService.ISSUER).subject(UUID.randomUUID().toString()).claim("role", "SUPERUSER")
                        .issuedAt(now).expiresAt(now.plusSeconds(600)).build())).getTokenValue();
        assertErrorEnvelope(get(ADMIN_ROUTE, badRole), 401, "UNAUTHENTICATED");
    }

    @Test
    void wrongRoleIs403EnvelopeWithRequestId() {
        String customer = tokenFor(UUID.randomUUID(), Role.CUSTOMER);

        ApiResponse res = request(HttpMethod.GET, ADMIN_ROUTE, customer, null, Map.of("X-Request-Id", "req-403-check"));

        assertErrorEnvelope(res, 403, "FORBIDDEN");
        assertThat(res.error().get("request_id").asString()).isEqualTo("req-403-check");
        for (Role role : new Role[] {Role.RIDER, Role.RESTAURANT}) {
            assertErrorEnvelope(get("/api/admin/riders", tokenFor(UUID.randomUUID(), role)), 403, "FORBIDDEN");
        }
    }

    @Test
    void adminTokenIsAccepted() {
        ApiResponse res = get(ADMIN_ROUTE, tokenFor(UUID.randomUUID(), Role.ADMIN));

        assertThat(res.status()).isEqualTo(200);
    }

    @Test
    void accessTokenQueryParameterIsAcceptedOnGet() {
        String admin = adminToken();

        ApiResponse res = get(ADMIN_ROUTE + "?access_token=" + admin, null);

        assertThat(res.status()).as(res.raw()).isEqualTo(200);
        assertErrorEnvelope(get(ADMIN_ROUTE + "?access_token=garbage", null), 401, "UNAUTHENTICATED");
    }

    @Test
    void requestIdIsGeneratedWhenMissingOrUnsafe() {
        ApiResponse generated = get(ADMIN_ROUTE, null);
        String id = generated.headers().getFirst("X-Request-Id");
        assertThat(id).isNotBlank();
        UUID.fromString(id);

        ApiResponse unsafe = request(HttpMethod.GET, ADMIN_ROUTE, null, null,
                Map.of("X-Request-Id", "bad id with spaces"));
        assertThat(unsafe.headers().getFirst("X-Request-Id")).isNotEqualTo("bad id with spaces");
        assertErrorEnvelope(unsafe, 401, "UNAUTHENTICATED");

        ApiResponse ok = request(HttpMethod.GET, "/actuator/health", null, null, Map.of("X-Request-Id", "trace-123"));
        assertThat(ok.headers().getFirst("X-Request-Id")).isEqualTo("trace-123");
    }

    @Test
    void publicRoutesNeedNoTokenAndIgnoreAStaleOne() {
        assertThat(get("/actuator/health", null).status()).isEqualTo(200);

        ApiResponse login = post("/api/auth/login", "stale.garbage.token",
                json(Map.of("email", ADMIN_EMAIL, "password", ADMIN_PASSWORD)));
        assertThat(login.status()).as(login.raw()).isEqualTo(200);

        ApiResponse eval = post("/api/eval/actors", "stale.garbage.token", "{}");
        assertThat(eval.status()).as(eval.raw()).isEqualTo(200);
    }
}
