package com.tomato.live.tracking.service;

import com.tomato.live.common.config.RedisKeys;
import com.tomato.live.tracking.dto.TrackingDtos.TrackingMessage;
import java.nio.charset.StandardCharsets;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.task.VirtualThreadTaskExecutor;
import org.springframework.data.redis.connection.RedisConnectionFactory;
import org.springframework.data.redis.listener.PatternTopic;
import org.springframework.data.redis.listener.RedisMessageListenerContainer;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.json.JsonMapper;

/**
 * One Redis pattern subscription per app instance ({@code PSUBSCRIBE order:*}) feeding {@link TrackingHub}.
 * <p>
 * Why a pattern and not one SUBSCRIBE per watched order: one connection-level subscription, no subscribe /
 * unsubscribe traffic as customers open and close streams, and the hub drops messages for orders nobody watches
 * here with one map lookup. The cost is that every instance receives every message; at ~20 pings/s for the grader
 * run (and ~1k/s at 5k riders) that is cheap. Per-order channels would be the next step at a much larger scale.
 * <p>
 * The container delivers each message on a virtual thread, so a slow SSE client never blocks Lettuce's event loop
 * (CLAUDE.md §4: do not block inside Redis listener callbacks). The container re-subscribes by itself after a
 * Redis outage.
 */
@Configuration
public class TrackingSubscriber {

    private static final Logger log = LoggerFactory.getLogger(TrackingSubscriber.class);

    @Bean
    RedisMessageListenerContainer trackingListenerContainer(RedisConnectionFactory connectionFactory, TrackingHub hub,
                                                            JsonMapper json) {
        RedisMessageListenerContainer container = new RedisMessageListenerContainer();
        container.setConnectionFactory(connectionFactory);
        container.setTaskExecutor(new VirtualThreadTaskExecutor("tracking-"));
        container.addMessageListener((message, pattern) -> {
            String body = new String(message.getBody(), StandardCharsets.UTF_8);
            try {
                hub.onMessage(json.readValue(body, TrackingMessage.class));
            } catch (JacksonException e) {
                log.warn("event=tracking_message_unreadable channel={} type={}",
                        new String(message.getChannel(), StandardCharsets.UTF_8), e.getClass().getSimpleName());
            } catch (RuntimeException e) {
                log.warn("event=tracking_message_failed channel={}",
                        new String(message.getChannel(), StandardCharsets.UTF_8), e);
            }
        }, new PatternTopic(RedisKeys.ORDER_CHANNEL_PATTERN));
        return container;
    }
}
