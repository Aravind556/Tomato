package com.tomato.live.orders.service;

import com.tomato.live.auth.repository.UserRepository;
import com.tomato.live.common.error.ApiException;
import com.tomato.live.common.error.ErrorCode;
import com.tomato.live.common.geo.Geo;
import com.tomato.live.common.security.AuthUser;
import com.tomato.live.common.security.Role;
import com.tomato.live.dispatch.repository.OfferRepository;
import com.tomato.live.dispatch.service.DispatchLifecycle;
import com.tomato.live.dispatch.service.SurgeService;
import com.tomato.live.events.entity.OrderEvent;
import com.tomato.live.events.entity.OrderEventType;
import com.tomato.live.events.repository.OrderEventRepository;
import com.tomato.live.events.service.OrderEventLog;
import com.tomato.live.orders.dto.OrderDtos.CreateOrderRequest;
import com.tomato.live.orders.dto.OrderDtos.OrderView;
import com.tomato.live.orders.entity.Order;
import com.tomato.live.orders.entity.OrderStatus;
import com.tomato.live.orders.entity.PaymentStatus;
import com.tomato.live.orders.repository.OrderRepository;
import com.tomato.live.orders.service.OrderPricing.Quote;
import com.tomato.live.restaurants.entity.Restaurant;
import com.tomato.live.restaurants.repository.RestaurantRepository;
import java.util.EnumSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Orders: idempotent create, read with ownership, and the state machine. Every write is a native
 * conditional statement plus an {@code order_events} row in the same transaction; responses are built
 * from a fresh read of the row and its events.
 */
@Service
public class OrderService {

    private static final Logger log = LoggerFactory.getLogger(OrderService.class);

    static final double DEFAULT_DROPOFF_MIN_M = 1_000;
    static final double DEFAULT_DROPOFF_MAX_M = 4_000;
    static final int MAX_IDEMPOTENCY_KEY_LENGTH = 255;
    /** Re-tries of read → check → conditional UPDATE when the row changed in between but the move is still legal. */
    static final int MAX_TRANSITION_ATTEMPTS = 3;
    /** Offer events that name a rider ({@code payload.rider_id}); shown only to admins unless about the order's rider. */
    static final Set<OrderEventType> RIDER_OFFER_EVENTS = EnumSet.of(OrderEventType.OFFER_CREATED,
            OrderEventType.OFFER_ACCEPTED, OrderEventType.OFFER_DECLINED, OrderEventType.OFFER_EXPIRED,
            OrderEventType.OFFER_LATE_ACCEPT_REJECTED, OrderEventType.OFFER_CANCELLED);

    private final OrderRepository orders;
    private final OrderEventRepository events;
    private final RestaurantRepository restaurants;
    private final UserRepository users;
    private final OrderEventLog eventLog;
    private final ApplicationEventPublisher publisher;
    private final OfferRepository offers;
    private final DispatchLifecycle dispatch;
    private final SurgeService surge;

    public OrderService(OrderRepository orders, OrderEventRepository events, RestaurantRepository restaurants,
                        UserRepository users, OrderEventLog eventLog, ApplicationEventPublisher publisher,
                        OfferRepository offers, DispatchLifecycle dispatch, SurgeService surge) {
        this.orders = orders;
        this.events = events;
        this.restaurants = restaurants;
        this.users = users;
        this.eventLog = eventLog;
        this.publisher = publisher;
        this.offers = offers;
        this.dispatch = dispatch;
        this.surge = surge;
    }

    /** {@code replayed} = the key was already used with the same body; the order is the original one. */
    public record CreateResult(OrderView order, boolean replayed) {
    }

    // ------------------------------------------------------------------ create

    @Transactional
    public CreateResult create(AuthUser caller, String idempotencyKey, CreateOrderRequest request) {
        String key = idempotencyKey == null ? "" : idempotencyKey.trim();
        if (key.isEmpty()) {
            throw new ApiException(ErrorCode.IDEMPOTENCY_KEY_MISSING, "Missing required header Idempotency-Key",
                    Map.of("header", "Idempotency-Key"));
        }
        if (key.length() > MAX_IDEMPOTENCY_KEY_LENGTH) {
            throw new ApiException(ErrorCode.VALIDATION_FAILED, "Idempotency-Key is too long",
                    Map.of("header", "Idempotency-Key", "max_length", MAX_IDEMPOTENCY_KEY_LENGTH));
        }
        if (caller.role() != Role.CUSTOMER) {
            throw new ApiException(ErrorCode.FORBIDDEN, "Only customers can place orders");
        }
        // A valid token can outlive its user (DB reset): never trust the role alone, and never let the FK fail.
        boolean customerExists = users.findById(caller.id()).map(u -> u.getRole() == Role.CUSTOMER).orElse(false);
        if (!customerExists) {
            throw new ApiException(ErrorCode.FORBIDDEN, "Customer account not found");
        }

        NormalizedOrder normalized = NormalizedOrder.from(request);
        Restaurant restaurant = restaurants.findById(normalized.restaurantId())
                .orElseThrow(() -> new ApiException(ErrorCode.NOT_FOUND, "Restaurant not found",
                        Map.of("restaurant_id", normalized.restaurantId())));
        String requestHash = normalized.requestHash();

        Geo.Point dropoff = normalized.hasDropoff()
                ? new Geo.Point(normalized.dropoffLat(), normalized.dropoffLng())
                : Geo.randomPointAround(restaurant.getLat(), restaurant.getLng(), DEFAULT_DROPOFF_MIN_M,
                        DEFAULT_DROPOFF_MAX_M, ThreadLocalRandom.current());
        double distanceM = Geo.distanceMeters(restaurant.getLat(), restaurant.getLng(), dropoff.lat(), dropoff.lng());
        OrderPricing.requireDropoffInRange(distanceM);
        Quote quote = OrderPricing.quote(normalized.items(), distanceM, restaurant.getPrepMinutes(),
                surge.multiplierAt(restaurant.getLat(), restaurant.getLng())); // read from memory, fixed into the total

        List<UUID> inserted = orders.insertIfAbsent(caller.id(), restaurant.getId(), normalized.itemsJson(),
                quote.subtotal(), quote.deliveryFee(), quote.surgeMultiplier(), quote.total(), dropoff.lat(),
                dropoff.lng(), normalized.dropoffAddress(), key, requestHash, quote.promiseSeconds());

        if (!inserted.isEmpty()) {
            UUID orderId = inserted.getFirst();
            Map<String, Object> payload = new LinkedHashMap<>();
            payload.put("customer_id", caller.id());
            payload.put("restaurant_id", restaurant.getId());
            payload.put("idempotency_key", key);
            payload.put("status", OrderStatus.PLACED);
            payload.put("payment_status", PaymentStatus.PENDING);
            payload.put("items_count", normalized.items().size());
            payload.put("subtotal", OrderEventLog.money(quote.subtotal()));
            payload.put("delivery_fee", OrderEventLog.money(quote.deliveryFee()));
            payload.put("surge_multiplier", OrderEventLog.money(quote.surgeMultiplier()));
            payload.put("total", OrderEventLog.money(quote.total()));
            payload.put("distance_m", quote.distanceM());
            payload.put("dropoff_defaulted", !normalized.hasDropoff());
            payload.put("prep_minutes", restaurant.getPrepMinutes());
            payload.put("travel_s", quote.travelSeconds());
            payload.put("promise_s", quote.promiseSeconds());
            eventLog.append(orderId, OrderEventType.ORDER_PLACED, null, OrderStatus.PLACED, payload, caller);
            log.info("event=order_created order_id={} customer_id={} restaurant_id={} total={} distance_m={}",
                    orderId, caller.id(), restaurant.getId(), quote.total(), quote.distanceM());
            return new CreateResult(view(caller, orderId), false);
        }

        // Key already used by this customer. The conflicting row is committed (ON CONFLICT waited for it),
        // and READ COMMITTED gives this statement a fresh snapshot, so it is visible here.
        Order existing = orders.findByCustomerIdAndIdempotencyKey(caller.id(), key)
                .orElseThrow(() -> new IllegalStateException("idempotency conflict without a row"));
        if (!existing.getRequestHash().equals(requestHash)) {
            throw new ApiException(ErrorCode.IDEMPOTENCY_KEY_REUSED,
                    "Idempotency-Key was already used with a different request body",
                    Map.of("order_id", existing.getId()));
        }
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("idempotency_key", key);
        payload.put("customer_id", caller.id());
        payload.put("status", existing.getStatus());
        eventLog.append(existing.getId(), OrderEventType.ORDER_CREATE_REPLAYED, payload, caller);
        log.info("event=order_create_replayed order_id={} customer_id={}", existing.getId(), caller.id());
        return new CreateResult(view(caller, existing.getId()), true);
    }

    // ------------------------------------------------------------------ read

    @Transactional(readOnly = true)
    public OrderView get(AuthUser caller, UUID orderId) {
        Order order = load(orderId);
        if (!OrderTransitions.involved(caller, order.getCustomerId(), order.getRestaurantId(), order.getRiderId())) {
            throw new ApiException(ErrorCode.FORBIDDEN, "Not your order", Map.of("order_id", orderId));
        }
        return OrderView.of(order, visibleTimeline(caller, order), offered(order));
    }

    // ------------------------------------------------------------------ state machine

    /**
     * Read → check (precise error) → one conditional UPDATE whose WHERE repeats every contended guard.
     * If the UPDATE hits 0 rows the row changed in between: re-read and re-check, which yields the precise
     * error (e.g. ILLEGAL_TRANSITION for the losers of a race) or, if the move is still legal from the new
     * state, tries again (bounded).
     */
    @Transactional
    public OrderView changeStatus(AuthUser caller, UUID orderId, OrderStatus to, String reason) {
        for (int attempt = 1; attempt <= MAX_TRANSITION_ATTEMPTS; attempt++) {
            // Retries see fresh state: transition() has clearAutomatically = true, so findById re-reads the row.
            Order order = load(orderId);
            OrderStatus from = order.getStatus();
            ErrorCode error = OrderTransitions.check(from, order.getPaymentStatus(), order.getCustomerId(),
                    order.getRestaurantId(), order.getRiderId(), caller, to);
            if (error != null) {
                throw transitionError(error, orderId, from, to);
            }
            boolean riderGuard = OrderTransitions.requiresAssignedRider(from, to);
            String cleanReason = reason == null || reason.isBlank() ? null : reason.trim();
            int rows = orders.transition(orderId, from.name(), to.name(), cleanReason,
                    OrderTransitions.requiresPayment(from, to), riderGuard,
                    riderGuard && caller.role() == Role.RIDER, caller.id());
            if (rows == 1) {
                Map<String, Object> payload = new LinkedHashMap<>();
                payload.put("from", from);
                payload.put("to", to);
                payload.put("actor_id", caller.id());
                payload.put("actor_role", caller.role());
                if (cleanReason != null) {
                    payload.put("reason", cleanReason);
                }
                eventLog.append(orderId, OrderEventType.STATUS_CHANGED, from, to, payload, caller);
                // step 5: cancel the PENDING offer / release the rider, same transaction, order row already locked
                dispatch.afterTransition(orderId, from, to, caller);
                publisher.publishEvent(new OrderStatusChanged(orderId, from, to));
                log.info("event=order_status_changed order_id={} from={} to={} actor_id={} actor_role={}",
                        orderId, from, to, caller.id(), caller.role());
                return view(caller, orderId);
            }
            log.info("event=order_transition_conflict order_id={} from={} to={} attempt={}", orderId, from, to,
                    attempt);
        }
        throw new ApiException(ErrorCode.ILLEGAL_TRANSITION, "Order changed concurrently; retry",
                Map.of("order_id", orderId, "to", to));
    }

    private static ApiException transitionError(ErrorCode code, UUID orderId, OrderStatus from, OrderStatus to) {
        Map<String, Object> details = Map.of("order_id", orderId, "from", from, "to", to);
        String message = switch (code) {
            case ILLEGAL_TRANSITION -> "Cannot move " + from + " -> " + to;
            case PAYMENT_REQUIRED -> "Order must be PAID before it can be ACCEPTED";
            case FORBIDDEN -> "Not allowed to move this order " + from + " -> " + to;
            default -> code.name();
        };
        return new ApiException(code, message, details);
    }

    // ------------------------------------------------------------------ helpers

    private Order load(UUID orderId) {
        return orders.findById(orderId)
                .orElseThrow(() -> new ApiException(ErrorCode.NOT_FOUND, "Order not found",
                        Map.of("order_id", orderId)));
    }

    /** Fresh read of the row and its timeline as {@code caller} may see it (DB-filled columns included). */
    private OrderView view(AuthUser caller, UUID orderId) {
        Order order = load(orderId);
        return OrderView.of(order, visibleTimeline(caller, order), offered(order));
    }

    /**
     * Step 5 (CONTEXT.md §8a): the timeline is filtered by role. Admins see every event. Customers, restaurants and
     * the assigned rider do not see offers made to OTHER riders (who was offered, declined or let it expire); offer
     * events about the order's own rider stay visible.
     */
    private List<OrderEvent> visibleTimeline(AuthUser caller, Order order) {
        List<OrderEvent> all = events.findByOrderIdOrderBySeqAsc(order.getId());
        if (caller.role() == Role.ADMIN) {
            return all;
        }
        String ownRider = order.getRiderId() == null ? null : order.getRiderId().toString();
        return all.stream().filter(e -> !RIDER_OFFER_EVENTS.contains(e.getType())
                || (ownRider != null && e.getPayload() != null
                    && ownRider.equals(String.valueOf(e.getPayload().get("rider_id"))))).toList();
    }

    /** {@code dispatch.state = OFFERED}: READY, no rider, and a live (PENDING, unexpired) offer. */
    private boolean offered(Order order) {
        return order.getStatus() == OrderStatus.READY && order.getRiderId() == null
                && offers.existsLivePendingForOrder(order.getId());
    }
}
