package com.tomato.live.common.redis;

import com.tomato.live.common.config.AppProperties;
import java.util.concurrent.ThreadLocalRandom;
import java.util.random.RandomGenerator;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/** The one shared {@link RedisCircuitBreaker} (ping path, presence workers; later dispatch / tracking). */
@Configuration(proxyBeanMethods = false)
public class RedisResilienceConfig {

    @Bean
    RedisCircuitBreaker redisCircuitBreaker(AppProperties properties) {
        // ThreadLocalRandom must not be shared across threads: resolve it per call
        RandomGenerator random = () -> ThreadLocalRandom.current().nextLong();
        return new RedisCircuitBreaker(properties.redisBreaker(), System::nanoTime, random);
    }
}
