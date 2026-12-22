package com.tomato.live.common.security;

import static org.assertj.core.api.Assertions.assertThat;

import com.tomato.live.testsupport.IntegrationTestBase;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpMethod;

/** Security behaviours not covered by SecurityIT: query tokens and roles, token placement, public routes, envelope details. */
class SecurityEdgeIT extends IntegrationTestBase {

    private static final String ADMIN_ROUTE = "/api/admin/riders";

    @Test
    void wrongRoleViaAccessTokenQueryParamIs403Not401() {
        for (Role role : new Role[] {Role.CUSTOMER, Role.RESTAURANT, Role.RIDER}) {
            String token = tokenFor(UUID.randomUUID(), role);
            assertErrorEnvelope(get(ADMIN_ROUTE + "?access_token=" + token, null), 403, "FORBIDDEN");
        }
        assertThat(get(ADMIN_ROUTE + "?access_token=" + adminToken(), null).status()).isEqualTo(200);
    }

    @Test
    void accessTokenQueryParamIsOnlyHonouredOnGet() {
        // A POST with the token only in the query is unauthenticated (401), not a 405 from the route.
        ApiResponse res = request(HttpMethod.POST, ADMIN_ROUTE + "?access_token=" + adminToken(), null, "{}", Map.of());

        assertErrorEnvelope(res, 401, "UNAUTHENTICATED");
    }

    @Test
    void tokenInBothHeaderAndQueryIsRejectedWithTheEnvelope() {
        String admin = adminToken();

        ApiResponse res = get(ADMIN_ROUTE + "?access_token=" + admin, admin);

        assertErrorEnvelope(res, 401, "UNAUTHENTICATED");
    }

    @Test
    void nonBearerAuthorizationSchemesAreUnauthenticated() {
        ApiResponse basic = request(HttpMethod.GET, ADMIN_ROUTE, null, null,
                Map.of("Authorization", "Basic " + Base64.getEncoder()
                        .encodeToString("not-a-user:not-a-password".getBytes(StandardCharsets.UTF_8))));
        assertErrorEnvelope(basic, 401, "UNAUTHENTICATED");

        ApiResponse emptyBearer = request(HttpMethod.GET, ADMIN_ROUTE, null, null, Map.of("Authorization", "Bearer "));
        assertErrorEnvelope(emptyBearer, 401, "UNAUTHENTICATED");
    }

    @Test
    void securityErrorsAreJsonAndEchoTheCallerRequestId() {
        ApiResponse unauth = request(HttpMethod.GET, ADMIN_ROUTE, null, null, Map.of("X-Request-Id", "rid-401"));
        assertErrorEnvelope(unauth, 401, "UNAUTHENTICATED");
        assertThat(unauth.error().get("request_id").asString()).isEqualTo("rid-401");
        assertThat(unauth.headers().getContentType().toString()).startsWith("application/json");

        ApiResponse forbidden = request(HttpMethod.GET, ADMIN_ROUTE, tokenFor(UUID.randomUUID(), Role.RIDER), null,
                Map.of("X-Request-Id", "rid-403", "Accept", "text/event-stream"));
        assertErrorEnvelope(forbidden, 403, "FORBIDDEN");
        assertThat(forbidden.error().get("request_id").asString()).isEqualTo("rid-403");
        assertThat(forbidden.headers().getContentType().toString()).startsWith("application/json");
    }

    /**
     * SecurityConfig#bearerTokenResolver promises "a stale header can never turn a public call into
     * a 401", and CLAUDE.md lists docs as unauthenticated. Today only login / webhook / eval are
     * exempt, so /docs/** and /actuator/health answer 401 to a client that sends an old token.
     */
    @Test
    void publicDocsAndHealthIgnoreAStaleToken() {
        assertThat(get("/docs/openapi.json", "stale.garbage.token").status()).isEqualTo(200);
        assertThat(get("/actuator/health", "stale.garbage.token").status()).isEqualTo(200);
    }
}
