package com.tomato.live.auth;

import static org.assertj.core.api.Assertions.assertThat;

import com.tomato.live.testsupport.IntegrationTestBase;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.jwt.JwtDecoder;

class AuthIT extends IntegrationTestBase {

    @Autowired
    JwtDecoder jwtDecoder;

    @Test
    void adminLoginReturnsAdminTokenThatWorks() {
        ApiResponse res = post("/api/auth/login", null, json(Map.of("email", ADMIN_EMAIL, "password", ADMIN_PASSWORD)));

        assertThat(res.status()).as(res.raw()).isEqualTo(200);
        assertThat(names(res.body())).containsExactlyInAnyOrder("token", "role");
        assertThat(res.body().get("role").asString()).isEqualTo("ADMIN");
        String token = res.body().get("token").asString();
        Jwt jwt = jwtDecoder.decode(token);
        String adminId = jdbc.sql("SELECT id::text FROM users WHERE role = 'ADMIN'").query(String.class).single();
        assertThat(jwt.getSubject()).isEqualTo(adminId);

        assertThat(get("/api/admin/invariants", token).status()).isEqualTo(200);
    }

    @Test
    void emailIsCaseInsensitive() {
        ApiResponse res = post("/api/auth/login", null,
                json(Map.of("email", ADMIN_EMAIL.toUpperCase(), "password", ADMIN_PASSWORD)));

        assertThat(res.status()).isEqualTo(200);
    }

    @Test
    void wrongPasswordOrUnknownEmailIs401() {
        assertErrorEnvelope(post("/api/auth/login", null, json(Map.of("email", ADMIN_EMAIL, "password", "nope"))),
                401, "UNAUTHENTICATED");
        assertErrorEnvelope(post("/api/auth/login", null,
                json(Map.of("email", "ghost@test.local", "password", ADMIN_PASSWORD))), 401, "UNAUTHENTICATED");
    }

    @Test
    void passwordIsStoredAsBcrypt() {
        String hash = jdbc.sql("SELECT password_hash FROM users WHERE email = :e").param("e", ADMIN_EMAIL)
                .query(String.class).single();

        assertThat(hash).startsWith("$2").doesNotContain(ADMIN_PASSWORD);
    }
}
