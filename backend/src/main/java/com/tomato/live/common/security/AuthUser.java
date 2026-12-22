package com.tomato.live.common.security;

import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.security.core.GrantedAuthority;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.oauth2.core.OAuth2AuthenticatedPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.server.resource.InvalidBearerTokenException;

/**
 * The authenticated caller: {@code id} is the JWT {@code sub} (user id; for riders and restaurants it
 * is also the rider / restaurant id), {@code role} the JWT {@code role}. It is the principal of
 * Spring's {@code JwtAuthenticationToken}, so inject it with {@code @AuthenticationPrincipal AuthUser user}
 * or read it with {@link CurrentUser#get()}. Its single authority is {@code ROLE_<role>}.
 */
public record AuthUser(UUID id, Role role) implements OAuth2AuthenticatedPrincipal {

    /** Reads {@code sub} and {@code role} from a verified token; bad claims → 401 (invalid token). */
    public static AuthUser from(Jwt jwt) {
        try {
            return new AuthUser(UUID.fromString(jwt.getSubject()),
                    Role.valueOf(jwt.getClaimAsString(JwtService.ROLE_CLAIM)));
        } catch (RuntimeException e) {
            throw new InvalidBearerTokenException("Token has an invalid sub or role claim");
        }
    }

    public boolean isAdmin() {
        return role == Role.ADMIN;
    }

    @Override
    public String getName() {
        return id.toString();
    }

    @Override
    public Collection<? extends GrantedAuthority> getAuthorities() {
        return List.of(new SimpleGrantedAuthority(role.authority()));
    }

    @Override
    public Map<String, Object> getAttributes() {
        return Map.of("sub", id.toString(), JwtService.ROLE_CLAIM, role.name());
    }
}
