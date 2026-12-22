package com.tomato.live.common.error;

import io.swagger.v3.oas.annotations.Hidden;
import jakarta.servlet.RequestDispatcher;
import jakarta.servlet.http.HttpServletRequest;
import java.util.Map;
import org.springframework.boot.webmvc.error.ErrorController;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * Replaces Boot's /error page so that errors raised outside Spring MVC (servlet container, filters)
 * still produce the envelope and never leak exception details.
 */
@Hidden
@RestController
public class ErrorEnvelopeController implements ErrorController {

    @RequestMapping("${server.error.path:/error}")
    ResponseEntity<ApiErrorResponse> error(HttpServletRequest request) {
        int status = request.getAttribute(RequestDispatcher.ERROR_STATUS_CODE) instanceof Integer s ? s : 500;
        if (status < 400) {
            status = 500;
        }
        HttpStatus httpStatus = HttpStatus.resolve(status);
        if (httpStatus == null) {
            httpStatus = HttpStatus.INTERNAL_SERVER_ERROR;
        }
        ErrorCode code = ErrorCode.forStatus(httpStatus.value());
        String message = httpStatus.is5xxServerError() ? "Internal server error" : httpStatus.getReasonPhrase();
        return ResponseEntity.status(httpStatus)
                .contentType(MediaType.APPLICATION_JSON)
                .body(ApiErrorResponse.of(code, message, Map.of(), RequestIdFilter.current(request)));
    }
}
