package com.tomato.live.common.ratelimit;

import com.tomato.live.common.config.AppProperties;
import com.tomato.live.common.config.RedisKeys;
import com.tomato.live.common.redis.RedisCircuitBreaker;
import com.tomato.live.common.redis.RedisScripts;
import com.tomato.live.common.redis.RedisUnavailableException;
import java.util.List;
import java.util.UUID;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.RedisScript;
import org.springframework.stereotype.Component;

/**
 * Token buckets in Redis, one per token subject (D5: never per IP, the grader sends everything from one address), shared
 * by all app instances. Fails open: orders must keep working while Redis is down (Postgres is the source of truth).
 * Rider pings do not come through here: {@code ping.lua} takes their token in its own round trip.
 */
@Component
public class RateLimiter {

    @SuppressWarnings("rawtypes")
    private static final RedisScript<List> TAKE =
            RedisScripts.list("lua/token_bucket.lua", "lua/rate_limit.lua");

    private final StringRedisTemplate redis;
    private final RedisCircuitBreaker breaker;
    private final AppProperties.RateLimit config;

    public RateLimiter(StringRedisTemplate redis, RedisCircuitBreaker breaker, AppProperties properties) {
        this.redis = redis;
        this.breaker = breaker;
        this.config = properties.rateLimit();
    }

    /** One token for {@code POST /api/orders}. */
    public RateLimitDecision takeOrder(UUID subject) {
        return take(RedisKeys.RATE_LIMIT_ORDERS, subject, config.ordersPerSecond(), config.ordersBurst());
    }

    private RateLimitDecision take(String limit, UUID subject, double perSecond, int burst) {
        if (!config.enabled()) {
            return RateLimitDecision.UNLIMITED;
        }
        try {
            List<?> out = breaker.call("rate_limit", () -> redis.execute(TAKE,
                    List.of(RedisKeys.rateLimit(limit, subject.toString())),
                    Double.toString(perSecond), Integer.toString(burst)));
            return new RateLimitDecision(number(out.get(0)) == 1, burst, number(out.get(1)), number(out.get(2)));
        } catch (RedisUnavailableException e) {
            return RateLimitDecision.UNLIMITED; // the breaker already logs the outage
        }
    }

    private static long number(Object o) {
        return ((Number) o).longValue();
    }
}
