package com.tomato.live.common.error;

import com.tomato.live.common.db.DbRetry;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.ConstraintViolationException;
import java.sql.SQLTransientConnectionException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.TypeMismatchException;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.HttpStatusCode;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.core.AuthenticationException;
import org.springframework.validation.FieldError;
import org.springframework.web.HttpMediaTypeNotAcceptableException;
import org.springframework.web.HttpMediaTypeNotSupportedException;
import org.springframework.web.HttpRequestMethodNotSupportedException;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.MissingRequestHeaderException;
import org.springframework.web.bind.ServletRequestBindingException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.context.request.ServletWebRequest;
import org.springframework.web.context.request.WebRequest;
import org.springframework.web.method.annotation.HandlerMethodValidationException;
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException;
import org.springframework.web.servlet.NoHandlerFoundException;
import org.springframework.web.servlet.mvc.method.annotation.ResponseEntityExceptionHandler;
import org.springframework.web.servlet.resource.NoResourceFoundException;

/**
 * Renders every error raised inside Spring MVC into the single envelope
 * {"error":{"code","message","details","request_id"}}, always as application/json. Framework exceptions
 * (404, 405, 406, 415, malformed JSON, bean validation, missing headers) are routed through
 * {@link #handleExceptionInternal} so none of them fall back to Spring's default bodies.
 * A DB pool-acquisition timeout anywhere in an unexpected exception's cause chain becomes
 * 503 SERVICE_UNAVAILABLE with {@code Retry-After: 1} (CONTEXT.md D14; critical writes reach this only after
 * {@link DbRetry} gave up); everything else is 500 INTERNAL_ERROR.
 */
@RestControllerAdvice
public class GlobalExceptionHandler extends ResponseEntityExceptionHandler {

    private static final Logger log = LoggerFactory.getLogger(GlobalExceptionHandler.class);
    private static final String IDEMPOTENCY_KEY_HEADER = "Idempotency-Key";
    private static final String RETRY_AFTER_SECONDS = "1";
    private static final String SERVICE_UNAVAILABLE_MESSAGE = "Service temporarily unavailable, retry shortly";

    @ExceptionHandler(ApiException.class)
    ResponseEntity<Object> handleApi(ApiException ex, HttpServletRequest request) {
        if (ex.code().status().is5xxServerError()) {
            log.error("event=api_error code={} message={}", ex.code(), ex.getMessage(), ex);
        }
        return envelope(ex.code().status(), ex.code(), ex.getMessage(), ex.details(), new HttpHeaders(), request);
    }

    @ExceptionHandler(AccessDeniedException.class)
    ResponseEntity<Object> handleAccessDenied(AccessDeniedException ex, HttpServletRequest request) {
        return envelope(HttpStatus.FORBIDDEN, ErrorCode.FORBIDDEN, "Access denied", Map.of(), new HttpHeaders(),
                request);
    }

    @ExceptionHandler(AuthenticationException.class)
    ResponseEntity<Object> handleAuthentication(AuthenticationException ex, HttpServletRequest request) {
        return envelope(HttpStatus.UNAUTHORIZED, ErrorCode.UNAUTHENTICATED, "Authentication required", Map.of(),
                new HttpHeaders(), request);
    }

    @ExceptionHandler(ConstraintViolationException.class)
    ResponseEntity<Object> handleConstraintViolation(ConstraintViolationException ex, HttpServletRequest request) {
        List<Map<String, Object>> fields = new ArrayList<>();
        ex.getConstraintViolations().forEach(v -> fields.add(fieldError(lastNode(v.getPropertyPath().toString()),
                v.getMessage())));
        return envelope(HttpStatus.BAD_REQUEST, ErrorCode.VALIDATION_FAILED, "Request validation failed",
                Map.of("fields", fields), new HttpHeaders(), request);
    }

    @ExceptionHandler(Exception.class)
    ResponseEntity<Object> handleUnexpected(Exception ex, HttpServletRequest request) {
        SQLTransientConnectionException poolTimeout = DbRetry.poolAcquisitionTimeout(ex);
        if (poolTimeout != null) {
            // Hikari's message (pool name, total/active/idle/waiting) goes to the log only, never to the client.
            log.warn("event=db_pool_exhausted path={} type={} cause=\"{}\"", request.getRequestURI(),
                    ex.getClass().getName(), poolTimeout.getMessage());
            HttpHeaders headers = new HttpHeaders();
            headers.set(HttpHeaders.RETRY_AFTER, RETRY_AFTER_SECONDS);
            return envelope(HttpStatus.SERVICE_UNAVAILABLE, ErrorCode.SERVICE_UNAVAILABLE,
                    SERVICE_UNAVAILABLE_MESSAGE, Map.of(), headers, request);
        }
        log.error("event=unhandled_exception path={} type={}", request.getRequestURI(), ex.getClass().getName(), ex);
        return envelope(HttpStatus.INTERNAL_SERVER_ERROR, ErrorCode.INTERNAL_ERROR, "Internal server error", Map.of(),
                new HttpHeaders(), request);
    }

    // ---- Spring MVC exceptions with richer details ----

    @Override
    protected ResponseEntity<Object> handleMethodArgumentNotValid(MethodArgumentNotValidException ex,
            HttpHeaders headers, HttpStatusCode status, WebRequest request) {
        List<Map<String, Object>> fields = new ArrayList<>();
        for (FieldError fe : ex.getBindingResult().getFieldErrors()) {
            fields.add(fieldError(fe.getField(), fe.getDefaultMessage()));
        }
        ex.getBindingResult().getGlobalErrors()
                .forEach(ge -> fields.add(fieldError(ge.getObjectName(), ge.getDefaultMessage())));
        return envelope(HttpStatus.BAD_REQUEST, ErrorCode.VALIDATION_FAILED, "Request validation failed",
                Map.of("fields", fields), headers, servlet(request));
    }

    @Override
    protected ResponseEntity<Object> handleHandlerMethodValidationException(HandlerMethodValidationException ex,
            HttpHeaders headers, HttpStatusCode status, WebRequest request) {
        List<Map<String, Object>> fields = new ArrayList<>();
        ex.getParameterValidationResults().forEach(result -> {
            String name = result.getMethodParameter().getParameterName();
            result.getResolvableErrors().forEach(err -> {
                String field = err instanceof FieldError fe ? fe.getField() : name;
                fields.add(fieldError(field, err.getDefaultMessage()));
            });
        });
        return envelope(HttpStatus.BAD_REQUEST, ErrorCode.VALIDATION_FAILED, "Request validation failed",
                Map.of("fields", fields), headers, servlet(request));
    }

    @Override
    protected ResponseEntity<Object> handleHttpMessageNotReadable(HttpMessageNotReadableException ex,
            HttpHeaders headers, HttpStatusCode status, WebRequest request) {
        return envelope(HttpStatus.BAD_REQUEST, ErrorCode.VALIDATION_FAILED, "Malformed or unreadable JSON body",
                Map.of(), headers, servlet(request));
    }

    @Override
    protected ResponseEntity<Object> handleServletRequestBindingException(ServletRequestBindingException ex,
            HttpHeaders headers, HttpStatusCode status, WebRequest request) {
        if (ex instanceof MissingRequestHeaderException missing) {
            String header = missing.getHeaderName();
            ErrorCode code = IDEMPOTENCY_KEY_HEADER.equalsIgnoreCase(header)
                    ? ErrorCode.IDEMPOTENCY_KEY_MISSING
                    : ErrorCode.VALIDATION_FAILED;
            return envelope(HttpStatus.BAD_REQUEST, code, "Missing required header " + header,
                    Map.of("header", header), headers, servlet(request));
        }
        return envelope(HttpStatus.BAD_REQUEST, ErrorCode.VALIDATION_FAILED, "Invalid request", Map.of(), headers,
                servlet(request));
    }

    @Override
    protected ResponseEntity<Object> handleTypeMismatch(TypeMismatchException ex, HttpHeaders headers,
            HttpStatusCode status, WebRequest request) {
        String name = ex instanceof MethodArgumentTypeMismatchException m ? m.getName() : ex.getPropertyName();
        return envelope(HttpStatus.BAD_REQUEST, ErrorCode.VALIDATION_FAILED, "Invalid value for " + name,
                Map.of("fields", List.of(fieldError(name, "invalid value"))), headers, servlet(request));
    }

    /** Every other framework exception: keep its HTTP status (and headers such as Allow), use the envelope. */
    @Override
    protected ResponseEntity<Object> handleExceptionInternal(Exception ex, Object body, HttpHeaders headers,
            HttpStatusCode statusCode, WebRequest request) {
        if (request instanceof ServletWebRequest web && web.getResponse() != null
                && web.getResponse().isCommitted()) {
            // e.g. an SSE stream reaching its timeout: the status is long sent, an envelope would corrupt the body.
            log.debug("event=error_after_commit type={}", ex.getClass().getSimpleName());
            return null;
        }
        HttpServletRequest servletRequest = servlet(request);
        int status = statusCode.value();
        String message = switch (ex) {
            case NoResourceFoundException e -> "No route for " + e.getHttpMethod() + " /" + e.getResourcePath();
            case NoHandlerFoundException e -> "No route for " + e.getHttpMethod() + " " + e.getRequestURL();
            case HttpRequestMethodNotSupportedException e -> "Method " + e.getMethod() + " is not supported here";
            case HttpMediaTypeNotSupportedException e -> "Content type " + e.getContentType() + " is not supported";
            case HttpMediaTypeNotAcceptableException e -> "Only application/json responses are available here";
            default -> status >= 500 ? "Internal server error" : HttpStatus.valueOf(status).getReasonPhrase();
        };
        Map<String, Object> details = new LinkedHashMap<>();
        if (ex instanceof HttpRequestMethodNotSupportedException e && e.getSupportedMethods() != null) {
            details.put("supported_methods", List.of(e.getSupportedMethods()));
        }
        if (status >= 500) {
            log.error("event=framework_error status={} type={}", status, ex.getClass().getName(), ex);
        }
        if (status == HttpStatus.SERVICE_UNAVAILABLE.value()) {
            // same shape as the pool-exhaustion 503 (CONTEXT.md §3: SERVICE_UNAVAILABLE carries Retry-After)
            message = SERVICE_UNAVAILABLE_MESSAGE;
            HttpHeaders withRetry = new HttpHeaders();
            if (headers != null) {
                withRetry.putAll(headers);
            }
            withRetry.set(HttpHeaders.RETRY_AFTER, RETRY_AFTER_SECONDS);
            headers = withRetry;
        }
        return envelope(HttpStatus.valueOf(status), ErrorCode.forStatus(status), message, details, headers,
                servletRequest);
    }

    private ResponseEntity<Object> envelope(HttpStatus status, ErrorCode code, String message,
            Map<String, Object> details, HttpHeaders headers, HttpServletRequest request) {
        var body = ApiErrorResponse.of(code, message, details, RequestIdFilter.current(request));
        HttpHeaders out = new HttpHeaders();
        if (headers != null) {
            out.putAll(headers);
        }
        // A preset concrete Content-Type skips Accept negotiation, so an SSE / HTML / text client still gets
        // the real status and the JSON envelope instead of a bodiless 406.
        out.setContentType(MediaType.APPLICATION_JSON);
        return ResponseEntity.status(status).headers(out).body(body);
    }

    private static Map<String, Object> fieldError(String field, String message) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("field", toSnakeCase(field));
        m.put("message", message);
        return m;
    }

    private static String lastNode(String path) {
        int idx = path.indexOf('.');
        return idx >= 0 ? path.substring(idx + 1) : path;
    }

    /** riderCapacity → rider_capacity, near.lat stays near.lat. */
    static String toSnakeCase(String field) {
        if (field == null) {
            return null;
        }
        StringBuilder sb = new StringBuilder(field.length() + 8);
        for (int i = 0; i < field.length(); i++) {
            char c = field.charAt(i);
            if (Character.isUpperCase(c)) {
                if (i > 0 && field.charAt(i - 1) != '.') {
                    sb.append('_');
                }
                sb.append(Character.toLowerCase(c));
            } else {
                sb.append(c);
            }
        }
        return sb.toString();
    }

    private static HttpServletRequest servlet(WebRequest request) {
        return request instanceof ServletWebRequest swr ? swr.getRequest() : null;
    }
}
