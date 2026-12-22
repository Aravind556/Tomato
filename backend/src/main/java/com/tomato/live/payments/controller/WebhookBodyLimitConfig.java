package com.tomato.live.payments.controller;

import com.tomato.live.common.config.AppProperties;
import com.tomato.live.common.error.ErrorResponseWriter;
import org.springframework.boot.web.servlet.FilterRegistrationBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.Ordered;

/** Registers {@link WebhookBodyLimitFilter}: right after the request-id filter, before Spring Security. */
@Configuration(proxyBeanMethods = false)
class WebhookBodyLimitConfig {

    @Bean
    FilterRegistrationBean<WebhookBodyLimitFilter> webhookBodyLimitFilterRegistration(AppProperties properties,
                                                                                      ErrorResponseWriter writer) {
        var registration = new FilterRegistrationBean<>(
                new WebhookBodyLimitFilter(properties.webhook().maxBodyBytes(), writer));
        registration.setOrder(Ordered.HIGHEST_PRECEDENCE + 2);
        registration.addUrlPatterns(WebhookBodyLimitFilter.PATH);
        return registration;
    }
}
