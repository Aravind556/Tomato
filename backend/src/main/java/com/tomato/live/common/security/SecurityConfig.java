package com.tomato.live.common.security;

import static org.springframework.security.web.servlet.util.matcher.PathPatternRequestMatcher.pathPattern;

import com.tomato.live.common.config.AppProperties;
import com.tomato.live.common.error.ErrorCode;
import com.tomato.live.common.error.ErrorResponseWriter;
import jakarta.servlet.DispatcherType;
import jakarta.servlet.http.HttpServletResponse;
import java.util.List;
import java.util.Map;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.security.config.annotation.method.configuration.EnableMethodSecurity;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.annotation.web.configuration.EnableWebSecurity;
import org.springframework.security.config.annotation.web.configurers.AbstractHttpConfigurer;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.security.oauth2.core.OAuth2AuthenticationException;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.security.oauth2.jwt.JwtEncoder;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationConverter;
import org.springframework.security.oauth2.server.resource.web.BearerTokenResolver;
import org.springframework.security.oauth2.server.resource.web.DefaultBearerTokenResolver;
import org.springframework.security.web.AuthenticationEntryPoint;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.access.AccessDeniedHandler;
import org.springframework.security.web.util.matcher.OrRequestMatcher;
import org.springframework.security.web.util.matcher.RequestMatcher;

/**
 * Stateless JWT security (HS256 via the OAuth2 resource server). {@link #PUBLIC} lists every route that
 * needs no token: docs, health, the error page, login, the payment webhook and the eval hooks (the
 * eval controller only exists when enabled). The same matcher drives authorization and the bearer
 * resolver, so a stale token is ignored on every public route. Everything else needs a valid token;
 * {@code /api/admin/**} needs ADMIN. 401/403 bodies use the error envelope.
 */
@Configuration(proxyBeanMethods = false)
@EnableWebSecurity
@EnableMethodSecurity
public class SecurityConfig {

    static final RequestMatcher PUBLIC = new OrRequestMatcher(
            pathPattern("/docs/**"),
            pathPattern("/v3/api-docs/**"),
            pathPattern("/swagger-ui/**"),
            pathPattern("/swagger-ui.html"),
            pathPattern("/actuator/health/**"),
            pathPattern("/error"),
            pathPattern(HttpMethod.POST, "/api/auth/login"),
            pathPattern(HttpMethod.POST, "/api/payments/webhook"),
            pathPattern("/api/eval/**"));

    @Bean
    SecurityFilterChain securityFilterChain(HttpSecurity http, ErrorResponseWriter errorWriter) throws Exception {
        AuthenticationEntryPoint entryPoint = (request, response, ex) -> {
            boolean badToken = ex instanceof OAuth2AuthenticationException;
            response.setHeader(HttpHeaders.WWW_AUTHENTICATE, badToken ? "Bearer error=\"invalid_token\"" : "Bearer");
            errorWriter.write(request, response, HttpServletResponse.SC_UNAUTHORIZED, ErrorCode.UNAUTHENTICATED,
                    badToken ? "Invalid or expired token" : "Authentication required", Map.of());
        };
        AccessDeniedHandler accessDeniedHandler = (request, response, ex) -> errorWriter.write(request, response,
                HttpServletResponse.SC_FORBIDDEN, ErrorCode.FORBIDDEN, "Access denied", Map.of());

        http
                .csrf(AbstractHttpConfigurer::disable)
                .httpBasic(AbstractHttpConfigurer::disable)
                .formLogin(AbstractHttpConfigurer::disable)
                .logout(AbstractHttpConfigurer::disable)
                .requestCache(AbstractHttpConfigurer::disable)
                .sessionManagement(s -> s.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
                .authorizeHttpRequests(auth -> auth
                        // SSE (step 6): the REQUEST dispatch was authorized; the ASYNC re-dispatch that completes the
                        // stream is not authorized again (the token may have expired meanwhile).
                        .dispatcherTypeMatchers(DispatcherType.ASYNC).permitAll()
                        .requestMatchers(PUBLIC).permitAll()
                        .requestMatchers("/api/admin/**").hasRole(Role.ADMIN.name())
                        .anyRequest().authenticated())
                .oauth2ResourceServer(oauth -> oauth
                        .bearerTokenResolver(bearerTokenResolver())
                        .jwt(jwt -> jwt.jwtAuthenticationConverter(jwtAuthenticationConverter()))
                        .authenticationEntryPoint(entryPoint)
                        .accessDeniedHandler(accessDeniedHandler))
                .exceptionHandling(ex -> ex
                        .authenticationEntryPoint(entryPoint)
                        .accessDeniedHandler(accessDeniedHandler));
        return http.build();
    }

    /**
     * Spring's converter with {@link AuthUser} as the principal: {@code AuthUser.from} rejects a bad
     * {@code sub} or {@code role} (401), and the principal contributes the {@code ROLE_<role>} authority.
     * Scope claims are not used.
     */
    static JwtAuthenticationConverter jwtAuthenticationConverter() {
        JwtAuthenticationConverter converter = new JwtAuthenticationConverter();
        converter.setJwtPrincipalConverter(AuthUser::from);
        converter.setJwtGrantedAuthoritiesConverter(jwt -> List.of());
        return converter;
    }

    /**
     * Reads the token from {@code Authorization: Bearer} or, for SSE (EventSource cannot set headers),
     * from {@code ?access_token=} on GET. Public routes never read a token.
     */
    private static BearerTokenResolver bearerTokenResolver() {
        DefaultBearerTokenResolver delegate = new DefaultBearerTokenResolver();
        delegate.setAllowUriQueryParameter(true);
        return request -> PUBLIC.matches(request) ? null : delegate.resolve(request);
    }

    @Bean
    JwtEncoder jwtEncoder(AppProperties properties) {
        return JwtService.encoder(properties.jwt());
    }

    @Bean
    JwtDecoder jwtDecoder(AppProperties properties) {
        return JwtService.decoder(properties.jwt());
    }

    @Bean
    PasswordEncoder passwordEncoder() {
        return new BCryptPasswordEncoder();
    }
}
