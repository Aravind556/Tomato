package com.tomato.live.common.ratelimit;

import com.tomato.live.common.security.CurrentUser;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.util.UUID;
import java.util.function.Function;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.HttpMethod;
import org.springframework.web.servlet.HandlerInterceptor;
import org.springframework.web.servlet.config.annotation.InterceptorRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;

/**
 * Limits {@code POST /api/orders} and {@code POST /api/support/ask} per caller, after authentication and before the body
 * is read. An interceptor (not a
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
        registry.addInterceptor(limitPosts(limiter::takeOrder)).addPathPatterns("/api/orders");
        registry.addInterceptor(limitPosts(limiter::takeSupport)).addPathPatterns("/api/support/ask");
    }

    private static HandlerInterceptor limitPosts(Function<UUID, RateLimitDecision> take) {
        return new HandlerInterceptor() {
            @Override
            public boolean preHandle(HttpServletRequest request, HttpServletResponse response, Object handler) {
                if (HttpMethod.POST.matches(request.getMethod())) {
                    take.apply(CurrentUser.get().id()).enforce(response);
                }
                return true;
            }
        };
    }
}
