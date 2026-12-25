package com.tomato.live.tracking.service;

import com.tomato.live.common.config.RedisKeys;
import com.tomato.live.common.redis.RedisCircuitBreaker;
import com.tomato.live.orders.service.OrderStatusChanged;
import com.tomato.live.tracking.dto.TrackingDtos.TrackingMessage;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.event.TransactionPhase;
import org.springframework.transaction.event.TransactionalEventListener;
import tools.jackson.databind.json.JsonMapper;

/**
 * Publishes order changes to {@code order:{id}} for live tracking. Location messages do NOT come through here:
 * {@code lua/ping.lua} publishes them inside the ping's single round trip.
 * <p>
 * Tracking is best-effort: the order change is already committed, so a failed PUBLISH is logged and dropped, never
 * thrown (a client that missed it gets the truth from the next {@code snapshot} when it reconnects).
 */
@Component
public class TrackingPublisher {

    private static final Logger log = LoggerFactory.getLogger(TrackingPublisher.class);

    private final StringRedisTemplate redis;
    private final RedisCircuitBreaker breaker;
    private final JsonMapper json;

    public TrackingPublisher(StringRedisTemplate redis, RedisCircuitBreaker breaker, JsonMapper json) {
        this.redis = redis;
        this.breaker = breaker;
        this.json = json;
    }

    /**
     * Every status change → {@code status} message. AFTER_COMMIT: a client never sees a status that was rolled back.
     * Must not throw (it would turn a committed change into a 500 for the caller); {@link #publish} never does.
     */
    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT)
    public void onStatusChanged(OrderStatusChanged event) {
        publish(TrackingMessage.status(event.orderId(), event.from(), event.to()));
    }

    /** A rider accepted → {@code assigned} message. Called by {@code OfferService.accept} after its commit. */
    public void riderAssigned(UUID orderId, UUID riderId) {
        publish(TrackingMessage.assigned(orderId, riderId));
    }

    // ------------------------------------------------------------------

    /** One PUBLISH; skipped while the Redis breaker is not CLOSED; never throws. */
    public void publish(TrackingMessage message) {
        if (breaker.state() != RedisCircuitBreaker.State.CLOSED) {
            log.debug("event=tracking_publish_skipped order_id={} type={} reason=redis_breaker",
                    message.orderId(), message.type());
            return;
        }
        try {
            String body = json.writeValueAsString(message);
            breaker.run("tracking_publish",
                    () -> redis.convertAndSend(RedisKeys.orderChannel(message.orderId()), body));
        } catch (RuntimeException e) {
            log.warn("event=tracking_publish_failed order_id={} type={} error={}", message.orderId(), message.type(),
                    e.getClass().getSimpleName());
        }
    }
}
