package com.tomato.live.common.ratelimit;

import com.tomato.live.common.security.CurrentUser;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.HttpMethod;
import org.springframework.web.servlet.HandlerInterceptor;
import org.springframework.web.servlet.config.annotation.InterceptorRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;

/**
 * Limits {@code POST /api/orders} per caller, after authentication and before the body is read. An interceptor (not a
 * servlet filter), so a refusal goes through {@code GlobalExceptionHandler} like every other error.
 */
@Configuration(proxyBeanMethods = false)
public class RateLimitConfig implements WebMvcConfigurer {

    private final RateLimiter limiter;

    public RateLimitConfig(RateLimiter limiter) {
        this.limiter = limiter;
    }

    @Override
    public void addInterceptors(InterceptorRegistry registry) {
        registry.addInterceptor(new HandlerInterceptor() {
            @Override
            public boolean preHandle(HttpServletRequest request, HttpServletResponse response, Object handler) {
                if (HttpMethod.POST.matches(request.getMethod())) {
                    limiter.takeOrder(CurrentUser.get().id()).enforce(response);
                }
                return true;
            }
        }).addPathPatterns("/api/orders");
    }
}
