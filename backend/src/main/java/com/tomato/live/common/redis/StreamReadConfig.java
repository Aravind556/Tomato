package com.tomato.live.common.redis;

import com.tomato.live.common.config.AppProperties;
import org.springframework.boot.autoconfigure.condition.ConditionalOnExpression;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;

/**
 * The stream consumers' own connection factory ({@link StreamReadConnections}). Created only where the dispatch
 * workers run (same condition as {@code DispatchWorkers}). Destroyed after the workers (they depend on it), so a
 * consumer never loses its connection while it stops.
 */
@Configuration(proxyBeanMethods = false)
@ConditionalOnExpression("${app.workers.enabled:true} and ${app.dispatch.enabled:true}")
public class StreamReadConfig {

    @Bean
    StreamReadConnections streamReadConnections(LettuceConnectionFactory shared, AppProperties properties) {
        return new StreamReadConnections(shared, properties.dispatch().consumerCommandTimeout());
    }
}
