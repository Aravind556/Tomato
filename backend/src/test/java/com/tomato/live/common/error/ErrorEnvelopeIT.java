package com.tomato.live.common.error;

import static org.assertj.core.api.Assertions.assertThat;

import com.tomato.live.common.security.Role;
import com.tomato.live.testsupport.IntegrationTestBase;
import jakarta.validation.constraints.Min;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.http.HttpMethod;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/** Error paths that need a handler to trigger them, using a test-only controller. */
class ErrorEnvelopeIT extends IntegrationTestBase {

    @TestConfiguration
    static class TestRoutes {
        @Bean
        ErrorRaisingController errorRaisingController() {
            return new ErrorRaisingController();
        }
    }

    @RestController
    @RequestMapping("/api/test-errors")
    @Validated
    static class ErrorRaisingController {

        @GetMapping("/api-exception")
        String apiException() {
            throw new ApiException(ErrorCode.ILLEGAL_TRANSITION, "Cannot move READY -> ACCEPTED",
                    Map.of("from", "READY", "to", "ACCEPTED"));
        }

        @GetMapping("/forbidden")
        String forbidden() {
            throw new ApiException(ErrorCode.FORBIDDEN, "Not your order");
        }

        @GetMapping("/boom")
        String boom() {
            throw new IllegalStateException("secret internal detail");
        }

        @GetMapping("/needs-header")
        String needsHeader(@RequestHeader("Idempotency-Key") String key, @RequestHeader("X-Other") String other) {
            return key + other;
        }

        @GetMapping("/needs-other-header")
        String needsOtherHeader(@RequestHeader("X-Other") String other) {
            return other;
        }

        @GetMapping("/items/{id}")
        String typed(@PathVariable UUID id, @RequestParam @Min(1) int qty) {
            return id + ":" + qty;
        }
    }

    private String token() {
        return tokenFor(UUID.randomUUID(), Role.CUSTOMER);
    }

    @Test
    void apiExceptionRendersCodeStatusAndDetails() {
        ApiResponse res = get("/api/test-errors/api-exception", token());

        assertErrorEnvelope(res, 409, "ILLEGAL_TRANSITION");
        assertThat(res.error().get("message").asString()).isEqualTo("Cannot move READY -> ACCEPTED");
        assertThat(res.error().get("details").get("from").asString()).isEqualTo("READY");
    }

    @Test
    void unexpectedExceptionIs500WithoutLeakingInternals() {
        ApiResponse res = get("/api/test-errors/boom", token());

        assertErrorEnvelope(res, 500, "INTERNAL_ERROR");
        assertThat(res.raw()).doesNotContain("secret internal detail").doesNotContain("IllegalStateException");
    }

    @Test
    void missingIdempotencyKeyHeaderUsesItsOwnCode() {
        assertErrorEnvelope(get("/api/test-errors/needs-header", token()), 400, "IDEMPOTENCY_KEY_MISSING");

        ApiResponse other = get("/api/test-errors/needs-other-header", token());
        assertErrorEnvelope(other, 400, "VALIDATION_FAILED");
        assertThat(other.error().get("details").get("header").asString()).isEqualTo("X-Other");
    }

    @Test
    void badPathVariableAndParameterConstraintAre400() {
        assertErrorEnvelope(get("/api/test-errors/items/not-a-uuid?qty=1", token()), 400, "VALIDATION_FAILED");

        ApiResponse res = get("/api/test-errors/items/" + UUID.randomUUID() + "?qty=0", token());
        assertErrorEnvelope(res, 400, "VALIDATION_FAILED");
        assertThat(res.error().get("details").get("fields")).isNotEmpty();
    }

    @Test
    void requestIdFromCallerIsEchoedInErrorBody() {
        ApiResponse res = request(HttpMethod.GET, "/api/test-errors/boom", token(), null,
                Map.of("X-Request-Id", "caller-supplied-42"));

        assertThat(res.error().get("request_id").asString()).isEqualTo("caller-supplied-42");
    }
    /**
     * The envelope must survive content negotiation. SSE clients (EventSource, the grader's /track
     * client) send {@code Accept: text/event-stream}; an ownership error on /track must still be a
     * 403 envelope, not a bodiless 406. Same for browsers (text/html) and curl -H 'Accept: text/plain'.
     */
    @Test
    void errorsKeepTheirStatusAndJsonEnvelopeWhateverTheAcceptHeader() {
        for (String accept : new String[] {"text/event-stream", "text/html", "text/plain"}) {
            Map<String, String> headers = Map.of("Accept", accept);

            ApiResponse forbidden = request(HttpMethod.GET, "/api/test-errors/forbidden", token(), null, headers);
            assertErrorEnvelope(forbidden, 403, "FORBIDDEN");
            assertThat(forbidden.headers().getContentType().toString()).as(accept).startsWith("application/json");

            assertErrorEnvelope(request(HttpMethod.GET, "/api/test-errors/api-exception", token(), null, headers),
                    409, "ILLEGAL_TRANSITION");
            assertErrorEnvelope(request(HttpMethod.GET, "/api/does-not-exist", token(), null, headers),
                    404, "NOT_FOUND");
            assertErrorEnvelope(request(HttpMethod.GET, "/api/test-errors/boom", token(), null, headers),
                    500, "INTERNAL_ERROR");
        }
    }

    @Test
    void errorsRenderedInsideMvcAreJson() {
        ApiResponse res = get("/api/test-errors/api-exception", token());

        assertThat(res.headers().getContentType().toString()).startsWith("application/json");
    }

    /** Requests rejected by the security firewall never reach MVC; they go through /error. */
    @Test
    void firewallRejectionsUseTheErrorFallbackEnvelopeWithRequestId() {
        ApiResponse res = request(HttpMethod.GET, "/api/admin/invariants;jsessionid=abc",
                tokenFor(UUID.randomUUID(), Role.ADMIN), null, Map.of("X-Request-Id", "rid-firewall"));

        assertErrorEnvelope(res, 400, "VALIDATION_FAILED");
        assertThat(res.error().get("request_id").asString()).isEqualTo("rid-firewall");
    }
}
