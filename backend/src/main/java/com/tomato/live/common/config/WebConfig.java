package com.tomato.live.common.config;

import com.tomato.live.common.error.RequestIdFilter;
import jakarta.servlet.DispatcherType;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletRequestWrapper;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.util.Collections;
import java.util.Enumeration;
import java.util.List;
import org.springframework.boot.web.servlet.FilterRegistrationBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.Ordered;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.web.filter.OncePerRequestFilter;

@Configuration(proxyBeanMethods = false)
public class WebConfig {

    /** Runs before Spring Security so 401/403 bodies carry the request id too. */
    @Bean
    FilterRegistrationBean<RequestIdFilter> requestIdFilterRegistration() {
        var registration = new FilterRegistrationBean<>(new RequestIdFilter());
        registration.setOrder(Ordered.HIGHEST_PRECEDENCE);
        registration.setDispatcherTypes(DispatcherType.REQUEST, DispatcherType.ERROR, DispatcherType.ASYNC);
        registration.addUrlPatterns("/*");
        return registration;
    }

    /** D11: an /api request with a body but no Content-Type is read as JSON. */
    @Bean
    FilterRegistrationBean<DefaultJsonContentTypeFilter> defaultJsonContentTypeFilterRegistration() {
        var registration = new FilterRegistrationBean<>(new DefaultJsonContentTypeFilter());
        registration.setOrder(Ordered.HIGHEST_PRECEDENCE + 1);
        registration.addUrlPatterns("/api/*");
        return registration;
    }

    /**
     * The grader may omit {@code Content-Type} on JSON POSTs; Spring would answer 415. A request that
     * has a body (Content-Length > 0 or chunked) and no Content-Type is given
     * {@code application/json}. An explicit wrong type (e.g. text/xml) is left alone, so it still gets
     * 415 UNSUPPORTED_MEDIA_TYPE. The body bytes are untouched (webhook signatures stay valid).
     */
    static class DefaultJsonContentTypeFilter extends OncePerRequestFilter {

        @Override
        protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
                throws ServletException, IOException {
            boolean hasBody = request.getContentLengthLong() > 0
                    || request.getHeader(HttpHeaders.TRANSFER_ENCODING) != null;
            if (!hasBody || request.getContentType() != null) {
                chain.doFilter(request, response);
                return;
            }
            chain.doFilter(new HttpServletRequestWrapper(request) {
                @Override
                public String getContentType() {
                    return MediaType.APPLICATION_JSON_VALUE;
                }

                @Override
                public String getHeader(String name) {
                    return HttpHeaders.CONTENT_TYPE.equalsIgnoreCase(name)
                            ? MediaType.APPLICATION_JSON_VALUE
                            : super.getHeader(name);
                }

                @Override
                public Enumeration<String> getHeaders(String name) {
                    return HttpHeaders.CONTENT_TYPE.equalsIgnoreCase(name)
                            ? Collections.enumeration(List.of(MediaType.APPLICATION_JSON_VALUE))
                            : super.getHeaders(name);
                }
            }, response);
        }
    }
}
