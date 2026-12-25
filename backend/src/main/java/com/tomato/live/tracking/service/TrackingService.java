package com.tomato.live.tracking.service;

import com.tomato.live.common.config.AppProperties;
import com.tomato.live.common.error.ApiException;
import com.tomato.live.common.error.ErrorCode;
import com.tomato.live.common.redis.RedisUnavailableException;
import com.tomato.live.common.security.AuthUser;
import com.tomato.live.orders.dto.OrderDtos.OrderView;
import com.tomato.live.orders.entity.OrderStatus;
import com.tomato.live.orders.service.OrderService;
import com.tomato.live.restaurants.entity.Restaurant;
import com.tomato.live.restaurants.repository.RestaurantRepository;
import com.tomato.live.riders.repository.LocationStore;
import com.tomato.live.riders.repository.LocationStore.RiderPosition;
import com.tomato.live.tracking.dto.TrackingDtos.Point;
import com.tomato.live.tracking.dto.TrackingDtos.RiderLocation;
import com.tomato.live.tracking.dto.TrackingDtos.SnapshotEvent;
import com.tomato.live.tracking.dto.TrackingDtos.TrackingMessage;
import java.time.Duration;
import java.util.Map;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataAccessException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.TransactionException;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

/**
 * {@code GET /api/orders/{id}/track}: authorize, send a {@code snapshot}, then keep the stream open in
 * {@link TrackingHub}.
 * <p>
 * No transaction here on purpose: the stream lives for minutes, a transaction (and its pooled DB connection) must
 * not. {@code OrderService.get} opens and closes its own short read-only one.
 */
@Service
public class TrackingService {

    private static final Logger log = LoggerFactory.getLogger(TrackingService.class);

    private final OrderService orders;
    private final RestaurantRepository restaurants;
    private final LocationStore locations;
    private final EtaCalculator eta;
    private final TrackingHub hub;
    private final Duration emitterTimeout;

    public TrackingService(OrderService orders, RestaurantRepository restaurants, LocationStore locations,
                           EtaCalculator eta, TrackingHub hub, AppProperties properties) {
        this.orders = orders;
        this.restaurants = restaurants;
        this.locations = locations;
        this.eta = eta;
        this.hub = hub;
        this.emitterTimeout = properties.tracking().emitterTimeout();
    }

    /**
     * Opens a stream for {@code caller} on {@code orderId}: authorize (404 / 403 from {@code OrderService.get}),
     * send the {@code snapshot}, then register for live events. A finished order gets its snapshot and the stream
     * closes; too many open streams for the order → 429.
     * <p>
     * An event published between reading the order and registering never reaches this stream (Pub/Sub keeps no
     * history). A missed DELIVERED would leave it open until the timeout, so the order is read once more after
     * registering and any difference is replayed; other viewers may see that event twice, which is harmless.
     */
    public SseEmitter subscribe(AuthUser caller, UUID orderId) {
        OrderView order = orders.get(caller, orderId);
        EtaCalculator.Route route = route(order);

        RiderPosition position = lastPosition(order.riderId());
        EtaCalculator.Eta estimate = position == null ? null
                : eta.estimate(order.status(), position.lat(), position.lng(), position.speedMps(), route);

        SnapshotEvent snapshot = new SnapshotEvent(order.id(), order.status(), order.riderId(),
                position == null ? null
                        : new RiderLocation(position.lat(), position.lng(), position.heading(), position.tsMs()),
                estimate == null ? null : estimate.seconds(), estimate == null ? null : estimate.phase().name(),
                order.promisedAt(), new Point(route.pickupLat(), route.pickupLng()),
                new Point(route.dropoffLat(), route.dropoffLng()));

        SseEmitter emitter = new SseEmitter(emitterTimeout.toMillis());
        if (order.status() == OrderStatus.DELIVERED || order.status() == OrderStatus.CANCELLED) {
            TrackingHub.send(emitter, "snapshot", snapshot); // buffered until Spring opens the response
            emitter.complete();
            return emitter;
        }
        // Snapshot BEFORE register, so no live event can overtake it.
        TrackingHub.send(emitter, "snapshot", snapshot);
        if (!hub.register(order.id(), order.status(), order.riderId(), route, emitter)) {
            throw new ApiException(ErrorCode.RATE_LIMITED, "Too many open tracking streams for this order",
                    Map.of("order_id", orderId));
        }
        try {
            OrderView now = orders.get(caller, orderId);
            replayMissedChanges(order, now);
            hub.catchUp(now.id(), now.status(), now.riderId()); // a message lost earlier, before this viewer came
        } catch (RuntimeException e) {
            // The emitter never reaches Spring, so none of its cleanup callbacks would ever fire.
            hub.unregister(order.id(), emitter);
            throw e;
        }
        return emitter;
    }

    /**
     * {@code eta_seconds} of the order JSON: the same estimate as the {@code snapshot}, or null when no rider is on
     * the way or it cannot be computed (position unknown, Redis down, no pooled connection): an optional field never
     * fails the order request. No authorization here: {@code order} is what {@code OrderService.get} already returned
     * to this caller.
     */
    public Long etaSeconds(OrderView order) {
        if (order.status() != OrderStatus.READY && order.status() != OrderStatus.PICKED_UP) {
            return null;
        }
        try {
            RiderPosition position = lastPosition(order.riderId());
            if (position == null) {
                return null;
            }
            EtaCalculator.Eta estimate = eta.estimate(order.status(), position.lat(), position.lng(),
                    position.speedMps(), route(order));
            return estimate == null ? null : estimate.seconds();
        } catch (DataAccessException | TransactionException e) { // e.g. pool exhausted: expected under load
            log.warn("event=order_eta_failed order_id={} error={}", order.id(), e.getClass().getSimpleName());
            return null;
        } catch (RuntimeException e) {
            log.warn("event=order_eta_failed order_id={}", order.id(), e);
            return null;
        }
    }

    private EtaCalculator.Route route(OrderView order) {
        Restaurant restaurant = restaurants.findById(order.restaurantId())
                .orElseThrow(() -> new ApiException(ErrorCode.NOT_FOUND, "Restaurant not found",
                        Map.of("restaurant_id", order.restaurantId())));
        return new EtaCalculator.Route(restaurant.getLat(), restaurant.getLng(), order.dropoff().lat(),
                order.dropoff().lng());
    }

    private void replayMissedChanges(OrderView before, OrderView now) {
        if (now.riderId() != null && !now.riderId().equals(before.riderId())) {
            hub.onMessage(TrackingMessage.assigned(now.id(), now.riderId()));
        }
        if (now.status() != before.status()) {
            hub.onMessage(TrackingMessage.status(now.id(), before.status(), now.status()));
        }
    }

    /** The rider's last position, or null: no rider yet, unknown to Redis, or Redis down (the stream still works). */
    private RiderPosition lastPosition(UUID riderId) {
        if (riderId == null) {
            return null;
        }
        try {
            return locations.riderPosition(riderId).orElse(null);
        } catch (RedisUnavailableException e) {
            log.warn("event=tracking_snapshot_without_position rider_id={}", riderId);
            return null;
        }
    }
}
