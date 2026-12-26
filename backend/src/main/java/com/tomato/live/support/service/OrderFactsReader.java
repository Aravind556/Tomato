package com.tomato.live.support.service;

import com.tomato.live.common.config.AppProperties;
import com.tomato.live.common.error.ApiException;
import com.tomato.live.common.error.ErrorCode;
import com.tomato.live.common.geo.Geo;
import com.tomato.live.common.redis.RedisUnavailableException;
import com.tomato.live.events.entity.OrderEvent;
import com.tomato.live.events.entity.OrderEventType;
import com.tomato.live.orders.entity.Order;
import com.tomato.live.orders.entity.OrderStatus;
import com.tomato.live.orders.entity.PaymentStatus;
import com.tomato.live.orders.repository.OrderRepository;
import com.tomato.live.restaurants.entity.Restaurant;
import com.tomato.live.restaurants.repository.RestaurantRepository;
import com.tomato.live.riders.repository.LocationStore;
import com.tomato.live.riders.repository.LocationStore.RiderPosition;
import com.tomato.live.support.repository.SupportRepository;
import com.tomato.live.tracking.service.EtaCalculator;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.function.Function;
import java.util.stream.Collectors;
import org.springframework.data.domain.Limit;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Builds {@link OrderFacts} from the order row, its event log and the rider's position. No authorization here: callers
 * have already checked that the order may be seen.
 */
@Component
public class OrderFactsReader {

    /** Closer than this to its next stop, a standing rider is waiting or handing over, not stalled. */
    private static final double AT_STOP_M = 150;

    private record Loaded(List<Order> orders, Map<UUID, List<OrderEvent>> events, Map<UUID, Restaurant> restaurants,
                          Instant now) {
    }

    private final SupportRepository support;
    private final OrderRepository orders;
    private final RestaurantRepository restaurants;
    private final LocationStore locations;
    private final EtaCalculator eta;
    private final DelayClassifier classifier;
    private final AppProperties.Support config;
    private final TransactionTemplate snapshot;

    public OrderFactsReader(SupportRepository support, OrderRepository orders, RestaurantRepository restaurants,
                            LocationStore locations, EtaCalculator eta, DelayClassifier classifier,
                            AppProperties properties, PlatformTransactionManager transactionManager) {
        this.support = support;
        this.orders = orders;
        this.restaurants = restaurants;
        this.locations = locations;
        this.eta = eta;
        this.classifier = classifier;
        this.config = properties.support();
        // One snapshot for the row and its events: a status change in between must not give a READY row whose log
        // already says PICKED_UP. The transaction ends before Redis is read.
        this.snapshot = new TransactionTemplate(transactionManager);
        this.snapshot.setReadOnly(true);
        this.snapshot.setIsolationLevel(TransactionDefinition.ISOLATION_REPEATABLE_READ);
    }

    public OrderFacts read(UUID orderId) {
        Loaded loaded = snapshot.execute(tx -> load(orders.findById(orderId).map(List::of).orElse(List.of())));
        if (loaded.orders().isEmpty()) {
            throw new ApiException(ErrorCode.NOT_FOUND, "Order not found", Map.of("order_id", orderId));
        }
        return facts(loaded.orders().getFirst(), loaded);
    }

    /** Unfinished orders that are late or have a delay reason, earliest promise first. */
    public List<OrderFacts> delayed() {
        Loaded loaded = snapshot.execute(tx -> load(support.findUnfinished(
                Instant.ofEpochMilli(support.databaseNowMs()), Limit.of(config.maxListed()))));
        return loaded.orders().stream().map(o -> facts(o, loaded)).filter(this::needsAttention).toList();
    }

    /** A customer who is still paying for a new order is not a delay for ops yet. */
    private boolean needsAttention(OrderFacts f) {
        return f.late() || f.delays().stream().anyMatch(d -> d.code() != DelayReason.PAYMENT_PENDING
                || d.minutes() >= config.slowPayment().toMinutes());
    }

    private Loaded load(List<Order> found) {
        List<UUID> ids = found.stream().map(Order::getId).toList();
        Map<UUID, List<OrderEvent>> events = ids.isEmpty() ? Map.of()
                : support.findEvents(ids).stream().collect(Collectors.groupingBy(OrderEvent::getOrderId));
        Set<UUID> restaurantIds = found.stream().map(Order::getRestaurantId).collect(Collectors.toSet());
        Map<UUID, Restaurant> places = restaurants.findAllById(restaurantIds).stream()
                .collect(Collectors.toMap(Restaurant::getId, Function.identity()));
        return new Loaded(found, events, places, Instant.ofEpochMilli(support.databaseNowMs()));
    }

    private OrderFacts facts(Order order, Loaded loaded) {
        List<OrderEvent> events = loaded.events().getOrDefault(order.getId(), List.of());
        Restaurant restaurant = loaded.restaurants().get(order.getRestaurantId()); // never null: foreign key
        OrderStatus status = order.getStatus();
        Instant now = loaded.now();

        Instant finishedAt = status == OrderStatus.DELIVERED ? changedTo(events, OrderStatus.DELIVERED)
                : status == OrderStatus.CANCELLED ? changedTo(events, OrderStatus.CANCELLED) : null;
        Instant until = finishedAt == null ? now : finishedAt;
        Instant paidAt = at(events, OrderEventType.PAYMENT_SUCCEEDED);
        Instant acceptedAt = changedTo(events, OrderStatus.ACCEPTED);
        Instant readyAt = changedTo(events, OrderStatus.READY);
        Instant pickedUpAt = changedTo(events, OrderStatus.PICKED_UP);
        int expired = (int) events.stream().filter(e -> e.getType() == OrderEventType.OFFER_EXPIRED).count();

        // Where the rider is now, the ETA, and whether it stands still away from its next stop
        RiderPosition position = lastPosition(order);
        EtaCalculator.Eta estimate = position == null ? null : eta.estimate(status, position.lat(), position.lng(),
                position.speedMps(), new EtaCalculator.Route(restaurant.getLat(), restaurant.getLng(),
                        order.getDropoffLat(), order.getDropoffLng()));
        Double toStopM = position == null ? null : status == OrderStatus.PICKED_UP
                ? Geo.distanceMeters(position.lat(), position.lng(), order.getDropoffLat(), order.getDropoffLng())
                : Geo.distanceMeters(position.lat(), position.lng(), restaurant.getLat(), restaurant.getLng());
        boolean stalled = toStopM != null && toStopM > AT_STOP_M && stalled(order.getId(), now);

        List<DelayClassifier.Finding> delays = classifier.classify(new DelayClassifier.History(status,
                order.getPaymentStatus() == PaymentStatus.PAID, until, order.getCreatedAt(), paidAt, acceptedAt,
                readyAt, order.getAssignedAt(), prepMinutes(events), expired,
                events.stream().anyMatch(e -> e.getType() == OrderEventType.DISPATCH_RETRY_SCHEDULED),
                events.stream().anyMatch(e -> e.getType() == OrderEventType.RIDER_WENT_OFFLINE), stalled,
                pickupDistanceM(events, order.getRiderId()),
                Geo.distanceMeters(restaurant.getLat(), restaurant.getLng(), order.getDropoffLat(),
                        order.getDropoffLng()), order.getSurgeMultiplier()));

        Long late = null;
        Long left = null;
        if (order.getPromisedAt() != null && status != OrderStatus.CANCELLED) {
            Duration past = Duration.between(order.getPromisedAt(), until);
            if (past.isPositive()) {
                late = minutesUp(past.toSeconds());
            } else if (finishedAt == null) {
                left = Math.max(1, past.negated().toMinutes()); // never "within 0 min"
            }
        }

        List<OrderFacts.Step> steps = new ArrayList<>();
        step(steps, "order placed", order.getCreatedAt(), now);
        step(steps, "payment received", paidAt, now);
        step(steps, "restaurant confirmed the order", acceptedAt, now);
        step(steps, "food ready", readyAt, now);
        step(steps, "rider assigned", order.getAssignedAt(), now);
        step(steps, "food picked up by the rider", pickedUpAt, now);
        if (finishedAt != null) {
            step(steps, status == OrderStatus.DELIVERED ? "order delivered" : "order cancelled", finishedAt, now);
        }

        Set<OrderStatus> reached = EnumSet.of(OrderStatus.PLACED, status);
        events.stream().map(OrderEvent::getToStatus).filter(s -> s != null).forEach(reached::add);
        Long etaSeconds = estimate == null ? null : estimate.seconds();
        return new OrderFacts(order.getId(), status, reached, order.getPaymentStatus(), order.getRiderId() != null,
                List.copyOf(steps), late, left, etaSeconds,
                etaSeconds == null ? null : minutesUp(etaSeconds), toStopM == null ? null : Math.round(toStopM),
                expired, delays);
    }

    /** Only while a rider is on the road for this order; null also when Redis is down (the answer goes without it). */
    private RiderPosition lastPosition(Order order) {
        if (order.getRiderId() == null
                || (order.getStatus() != OrderStatus.READY && order.getStatus() != OrderStatus.PICKED_UP)) {
            return null;
        }
        try {
            return locations.riderPosition(order.getRiderId()).orElse(null);
        } catch (RedisUnavailableException e) {
            return null; // the circuit breaker logs the outage
        }
    }

    private boolean stalled(UUID orderId, Instant now) {
        try {
            long since = now.minus(config.stalledFor().multipliedBy(2)).toEpochMilli();
            return classifier.stalled(locations.trail(orderId, since), now.toEpochMilli());
        } catch (RedisUnavailableException e) {
            return false;
        }
    }

    // ------------------------------------------------------------------ reading the log

    private static Instant at(List<OrderEvent> events, OrderEventType type) {
        return events.stream().filter(e -> e.getType() == type).map(OrderEvent::getAt).findFirst().orElse(null);
    }

    private static Instant changedTo(List<OrderEvent> events, OrderStatus to) {
        return events.stream().filter(e -> e.getType() == OrderEventType.STATUS_CHANGED && e.getToStatus() == to)
                .map(OrderEvent::getAt).findFirst().orElse(null);
    }

    private static Integer prepMinutes(List<OrderEvent> events) {
        return events.stream().filter(e -> e.getType() == OrderEventType.ORDER_PLACED)
                .map(e -> number(e, "prep_minutes")).filter(n -> n != null).map(Long::intValue).findFirst()
                .orElse(null);
    }

    /** How far the assigned rider was when it got the offer (its last offer for this order is the accepted one). */
    private static Long pickupDistanceM(List<OrderEvent> events, UUID riderId) {
        if (riderId == null) {
            return null;
        }
        return events.reversed().stream().filter(e -> e.getType() == OrderEventType.OFFER_CREATED
                        && e.getPayload() != null && riderId.toString().equals(String.valueOf(e.getPayload().get("rider_id"))))
                .map(e -> number(e, "distance_m")).filter(n -> n != null).findFirst().orElse(null);
    }

    private static Long number(OrderEvent e, String field) {
        return e.getPayload() != null && e.getPayload().get(field) instanceof Number n ? Math.round(n.doubleValue())
                : null;
    }

    private static void step(List<OrderFacts.Step> steps, String name, Instant at, Instant now) {
        if (at != null) {
            steps.add(new OrderFacts.Step(name, Math.max(0, Duration.between(at, now).toMinutes())));
        }
    }

    private static long minutesUp(long seconds) {
        return Math.max(1, (seconds + 59) / 60);
    }
}
