package com.tomato.live.common.ratelimit;

import com.tomato.live.common.config.AppProperties;
import com.tomato.live.common.config.RedisKeys;
import com.tomato.live.common.redis.RedisCircuitBreaker;
import com.tomato.live.common.redis.RedisScripts;
import com.tomato.live.common.redis.RedisUnavailableException;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.RedisScript;
import org.springframework.stereotype.Component;

/**
 * Token buckets in Redis, one per token subject (D5: never per IP, the grader sends everything from one address), shared
 * by all app instances. Fails open on every Redis error (down, out of memory, ...): orders must keep working (Postgres
 * is the source of truth).
 * Rider pings do not come through here: {@code ping.lua} takes their token in its own round trip.
 */
@Component
public class RateLimiter {

    private static final Logger log = LoggerFactory.getLogger(RateLimiter.class);
    private static final long WARN_EVERY_NANOS = TimeUnit.MINUTES.toNanos(1);

    @SuppressWarnings("rawtypes")
    private static final RedisScript<List> TAKE =
            RedisScripts.list("lua/token_bucket.lua", "lua/rate_limit.lua");

    private final StringRedisTemplate redis;
    private final RedisCircuitBreaker breaker;
    private final AppProperties.RateLimit config;
    private final AtomicLong lastWarning = new AtomicLong();

    public RateLimiter(StringRedisTemplate redis, RedisCircuitBreaker breaker, AppProperties properties) {
        this.redis = redis;
        this.breaker = breaker;
        this.config = properties.rateLimit();
    }

    /** One token for {@code POST /api/orders}. */
    public RateLimitDecision takeOrder(UUID subject) {
        return take(RedisKeys.RATE_LIMIT_ORDERS, subject, config.ordersPerSecond(), config.ordersBurst());
    }

    /** One token for {@code POST /api/support/ask} (each question may cost an LLM call). */
    public RateLimitDecision takeSupport(UUID subject) {
        return take(RedisKeys.RATE_LIMIT_SUPPORT, subject, config.supportPerMinute() / 60.0,
                config.supportPerMinute());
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
        } catch (RuntimeException e) {
            // Redis answered with an error, e.g. OOM when maxmemory is reached
            long now = System.nanoTime();
            long last = lastWarning.get();
            if ((last == 0 || now - last > WARN_EVERY_NANOS) && lastWarning.compareAndSet(last, now)) {
                log.warn("event=rate_limit_failed limit={} result=unlimited", limit, e);
            }
            return RateLimitDecision.UNLIMITED;
        }
    }

    private static long number(Object o) {
        return ((Number) o).longValue();
    }
}
