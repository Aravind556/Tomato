package com.tomato.live.common.security;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.tomato.live.common.config.AppProperties;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.security.core.GrantedAuthority;
import org.springframework.security.oauth2.jose.jws.MacAlgorithm;
import org.springframework.security.oauth2.jwt.JwsHeader;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.jwt.JwtClaimsSet;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.security.oauth2.jwt.JwtEncoderParameters;
import org.springframework.security.oauth2.jwt.JwtException;
import org.springframework.security.oauth2.server.resource.InvalidBearerTokenException;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken;

class JwtServiceTest {

    private static final String SECRET = "unit-test-secret-0123456789abcdefghijklmnop";
    private final AppProperties.Jwt props = new AppProperties.Jwt(SECRET, Duration.ofHours(24));
    private final JwtDecoder decoder = JwtService.decoder(props);

    @Test
    void issuesHs256TokenWithSubRoleAndTtl() {
        JwtService service = new JwtService(JwtService.encoder(props), props, Clock.systemUTC());
        UUID id = UUID.randomUUID();

        String token = service.issue(id, Role.RIDER);
        Jwt jwt = decoder.decode(token);

        assertThat(jwt.getHeaders().get("alg")).isEqualTo("HS256");
        assertThat(jwt.getSubject()).isEqualTo(id.toString());
        assertThat(jwt.getClaimAsString("role")).isEqualTo("RIDER");
        assertThat(jwt.getClaimAsString("iss")).isEqualTo(JwtService.ISSUER);
        assertThat(Duration.between(jwt.getIssuedAt(), jwt.getExpiresAt())).isEqualTo(Duration.ofHours(24));
    }

    @Test
    void rejectsTokensWithoutOurIssuer() {
        var encoder = JwtService.encoder(props);
        var header = JwsHeader.with(MacAlgorithm.HS256).build();
        Instant now = Instant.now();
        for (String issuer : new String[] {null, "someone-else"}) {
            var claims = JwtClaimsSet.builder().subject(UUID.randomUUID().toString()).claim("role", "ADMIN")
                    .issuedAt(now).expiresAt(now.plusSeconds(60));
            if (issuer != null) {
                claims.issuer(issuer);
            }
            String token = encoder.encode(JwtEncoderParameters.from(header, claims.build())).getTokenValue();
            assertThatThrownBy(() -> decoder.decode(token)).isInstanceOf(JwtException.class);
        }
    }

    @Test
    void ttlDefaultsTo24HoursAndIsConfigurable() {
        assertThat(new AppProperties.Jwt(SECRET, null).ttl()).isEqualTo(Duration.ofHours(24));

        AppProperties.Jwt shortTtl = new AppProperties.Jwt(SECRET, Duration.ofHours(2));
        String token = new JwtService(JwtService.encoder(shortTtl), shortTtl, Clock.systemUTC())
                .issue(UUID.randomUUID(), Role.ADMIN);
        Jwt jwt = JwtService.decoder(shortTtl).decode(token);
        assertThat(Duration.between(jwt.getIssuedAt(), jwt.getExpiresAt())).isEqualTo(Duration.ofHours(2));
    }

    @Test
    void rejectsSecretsShorterThan32Bytes() {
        assertThatThrownBy(() -> new AppProperties.Jwt("too-short", Duration.ofHours(1)))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("32 bytes");
        assertThatThrownBy(() -> new AppProperties.Jwt(null, null)).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void secretIsNotPrintedByToString() {
        assertThat(props.toString()).doesNotContain(SECRET);
    }

    @Test
    void tokenSignedWithAnotherSecretIsRejected() {
        AppProperties.Jwt other = new AppProperties.Jwt("another-secret-0123456789abcdefghijklmnop", Duration.ofHours(1));
        String forged = new JwtService(JwtService.encoder(other), other, Clock.systemUTC())
                .issue(UUID.randomUUID(), Role.ADMIN);

        assertThatThrownBy(() -> decoder.decode(forged)).isInstanceOf(JwtException.class);
    }

    @Test
    void expiredTokenIsRejected() {
        Clock past = Clock.fixed(Instant.now().minus(Duration.ofHours(30)), ZoneOffset.UTC);
        String expired = new JwtService(JwtService.encoder(props), props, past).issue(UUID.randomUUID(), Role.RIDER);

        assertThatThrownBy(() -> decoder.decode(expired)).isInstanceOf(JwtException.class);
    }

    @Test
    void converterMapsClaimsToAuthUserWithRoleAuthority() {
        UUID id = UUID.randomUUID();
        Jwt jwt = decoder.decode(new JwtService(JwtService.encoder(props), props, Clock.systemUTC())
                .issue(id, Role.RESTAURANT));

        var auth = SecurityConfig.jwtAuthenticationConverter().convert(jwt);

        assertThat(auth).isInstanceOf(JwtAuthenticationToken.class);
        assertThat(((JwtAuthenticationToken) auth).getToken()).isSameAs(jwt);
        assertThat(auth.getPrincipal()).isEqualTo(new AuthUser(id, Role.RESTAURANT));
        assertThat(AuthUser.from(jwt)).isEqualTo(new AuthUser(id, Role.RESTAURANT));
        assertThat(auth.getName()).isEqualTo(id.toString());
        // Exactly one role authority. FACTOR_BEARER is added by Spring Security 7 itself (how the
        // caller authenticated), it is not a role.
        assertThat(auth.getAuthorities()).extracting(GrantedAuthority::getAuthority)
                .containsExactlyInAnyOrder("ROLE_RESTAURANT", "FACTOR_BEARER");
        assertThat(auth.isAuthenticated()).isTrue();
    }

    @Test
    void converterRejectsUnknownRoleOrNonUuidSubject() {
        var encoder = JwtService.encoder(props);
        var header = JwsHeader.with(MacAlgorithm.HS256).build();
        Instant now = Instant.now();
        String badRole = encoder.encode(JwtEncoderParameters.from(header, JwtClaimsSet.builder().issuer(JwtService.ISSUER)
                .subject(UUID.randomUUID().toString()).claim("role", "SUPERUSER")
                .issuedAt(now).expiresAt(now.plusSeconds(60)).build())).getTokenValue();
        String badSub = encoder.encode(JwtEncoderParameters.from(header, JwtClaimsSet.builder().issuer(JwtService.ISSUER)
                .subject("not-a-uuid").claim("role", "ADMIN")
                .issuedAt(now).expiresAt(now.plusSeconds(60)).build())).getTokenValue();
        var converter = SecurityConfig.jwtAuthenticationConverter();

        assertThatThrownBy(() -> converter.convert(decoder.decode(badRole)))
                .isInstanceOf(InvalidBearerTokenException.class);
        assertThatThrownBy(() -> converter.convert(decoder.decode(badSub)))
                .isInstanceOf(InvalidBearerTokenException.class);
        assertThatThrownBy(() -> AuthUser.from(decoder.decode(badRole))).isInstanceOf(InvalidBearerTokenException.class);
    }
}
