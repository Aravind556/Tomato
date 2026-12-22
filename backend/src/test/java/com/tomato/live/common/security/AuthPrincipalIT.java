package com.tomato.live.common.security;

import static org.assertj.core.api.Assertions.assertThat;

import com.tomato.live.testsupport.IntegrationTestBase;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import tools.jackson.databind.JsonNode;

/**
 * CONTEXT.md §6: feature controllers get the caller with {@code @AuthenticationPrincipal AuthUser}
 * (or {@code CurrentUser.get()}). After the switch to Spring's JwtAuthenticationToken the principal
 * must still be our AuthUser record (a wrong principal type makes the argument silently null, and
 * every ownership check downstream would NPE or, worse, be skipped).
 */
class AuthPrincipalIT extends IntegrationTestBase {

    @TestConfiguration
    static class TestRoutes {
        @Bean
        PrincipalEchoController principalEchoController() {
            return new PrincipalEchoController();
        }
    }

    @RestController
    @RequestMapping("/api/test-principal")
    static class PrincipalEchoController {

        @GetMapping("/me")
        Map<String, Object> me(@AuthenticationPrincipal AuthUser user) {
            return echo(user);
        }

        @PostMapping("/me")
        Map<String, Object> postMe(@AuthenticationPrincipal AuthUser user) {
            return echo(user);
        }

        private static Map<String, Object> echo(AuthUser user) {
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("principal_present", user != null);
            out.put("id", user == null ? null : user.id().toString());
            out.put("role", user == null ? null : user.role().name());
            out.put("current_user_equal", user != null && user.equals(CurrentUser.get()));
            return out;
        }
    }

    @Test
    void everyRoleGetsANonNullAuthUserEqualToCurrentUser() {
        for (Role role : Role.values()) {
            UUID id = UUID.randomUUID();

            ApiResponse res = get("/api/test-principal/me", tokenFor(id, role));

            assertThat(res.status()).as("%s: %s", role, res.raw()).isEqualTo(200);
            JsonNode body = res.body();
            assertThat(body.get("principal_present").asBoolean()).as(role.name()).isTrue();
            assertThat(body.get("id").asString()).isEqualTo(id.toString());
            assertThat(body.get("role").asString()).isEqualTo(role.name());
            assertThat(body.get("current_user_equal").asBoolean()).isTrue();
        }
    }

    @Test
    void principalIsResolvedFromAQueryTokenOnGetAndFromTheHeaderOnPost() {
        UUID id = UUID.randomUUID();
        String token = tokenFor(id, Role.CUSTOMER);

        ApiResponse viaQuery = get("/api/test-principal/me?access_token=" + token, null);
        assertThat(viaQuery.status()).as(viaQuery.raw()).isEqualTo(200);
        assertThat(viaQuery.body().get("id").asString()).isEqualTo(id.toString());

        ApiResponse viaPost = post("/api/test-principal/me", token, "{}");
        assertThat(viaPost.status()).as(viaPost.raw()).isEqualTo(200);
        assertThat(viaPost.body().get("principal_present").asBoolean()).isTrue();
        assertThat(viaPost.body().get("role").asString()).isEqualTo("CUSTOMER");
    }

    @Test
    void withoutATokenTheControllerIsNeverReached() {
        assertErrorEnvelope(get("/api/test-principal/me", null), 401, "UNAUTHENTICATED");
    }
}
