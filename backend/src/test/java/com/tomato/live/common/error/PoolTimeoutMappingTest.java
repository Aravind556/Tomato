package com.tomato.live.common.error;

import static org.assertj.core.api.Assertions.assertThat;

import java.sql.SQLException;
import java.sql.SQLTransientConnectionException;
import org.hibernate.exception.JDBCConnectionException;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.http.HttpHeaders;
import org.springframework.http.ResponseEntity;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.transaction.CannotCreateTransactionException;
import org.springframework.web.context.request.ServletWebRequest;
import org.springframework.web.context.request.async.AsyncRequestTimeoutException;

/** CONTEXT.md D14: a DB pool-acquisition timeout anywhere in the cause chain → 503 SERVICE_UNAVAILABLE. */
class PoolTimeoutMappingTest {

    private static final String HIKARI_MESSAGE =
            "HikariPool-1 - Connection is not available, request timed out after 5000ms (total=20, active=20)";

    private final GlobalExceptionHandler handler = new GlobalExceptionHandler();

    @Test
    void transactionStartTimeoutIs503WithRetryAfterAndNoInternals() {
        // What a @Transactional service throws when Hikari times out: Spring → Hibernate → Hikari.
        var ex = new CannotCreateTransactionException("Could not open JPA EntityManager for transaction",
                new JDBCConnectionException("Unable to acquire JDBC Connection",
                        new SQLTransientConnectionException(HIKARI_MESSAGE)));

        ResponseEntity<Object> res = handle(ex);

        assertThat(res.getStatusCode().value()).isEqualTo(503);
        assertThat(res.getHeaders().getFirst(HttpHeaders.RETRY_AFTER)).isEqualTo("1");
        ApiErrorResponse.Body body = ((ApiErrorResponse) res.getBody()).error();
        assertThat(body.code()).isEqualTo("SERVICE_UNAVAILABLE");
        assertThat(body.details()).isEmpty();
        assertThat(body.requestId()).isEqualTo("rid-pool");
        assertThat(body.message()).doesNotContain("Hikari", "JDBC", "Connection", "5000");
    }

    @Test
    void repositoryCallTimeoutOutsideATransactionIs503() {
        var ex = new DataAccessResourceFailureException("Unable to acquire JDBC Connection",
                new SQLTransientConnectionException(HIKARI_MESSAGE));

        ResponseEntity<Object> res = handle(ex);

        assertThat(res.getStatusCode().value()).isEqualTo(503);
        assertThat(((ApiErrorResponse) res.getBody()).error().code()).isEqualTo("SERVICE_UNAVAILABLE");
    }

    @Test
    void otherDatabaseAndUnexpectedErrorsStay500WithoutRetryAfter() {
        var sqlError = new DataAccessResourceFailureException("connection refused",
                new SQLException("Connection refused", "08001"));
        var plain = new IllegalStateException("boom");

        for (Exception ex : new Exception[] {sqlError, plain}) {
            ResponseEntity<Object> res = handle(ex);

            assertThat(res.getStatusCode().value()).isEqualTo(500);
            assertThat(res.getHeaders().containsHeader(HttpHeaders.RETRY_AFTER)).isFalse();
            assertThat(((ApiErrorResponse) res.getBody()).error().code()).isEqualTo("INTERNAL_ERROR");
        }
    }

    @Test
    void framework503HasTheSameShapeAsThePool503() throws Exception {
        // e.g. an async/SSE request timeout: Spring's own 503 must also carry Retry-After (CONTEXT.md §3)
        MockHttpServletRequest request = new MockHttpServletRequest("GET", "/api/orders/x/track");
        request.setAttribute(RequestIdFilter.ATTRIBUTE, "rid-async");

        ResponseEntity<Object> res = handler.handleException(new AsyncRequestTimeoutException(),
                new ServletWebRequest(request, new MockHttpServletResponse()));

        assertThat(res.getStatusCode().value()).isEqualTo(503);
        assertThat(res.getHeaders().getFirst(HttpHeaders.RETRY_AFTER)).isEqualTo("1");
        ApiErrorResponse.Body body = ((ApiErrorResponse) res.getBody()).error();
        assertThat(body.code()).isEqualTo("SERVICE_UNAVAILABLE");
        assertThat(body.message()).isEqualTo("Service temporarily unavailable, retry shortly");
        assertThat(body.requestId()).isEqualTo("rid-async");
    }

    private ResponseEntity<Object> handle(Exception ex) {
        MockHttpServletRequest request = new MockHttpServletRequest("POST", "/api/orders");
        request.setAttribute(RequestIdFilter.ATTRIBUTE, "rid-pool");
        return handler.handleUnexpected(ex, request);
    }
}
