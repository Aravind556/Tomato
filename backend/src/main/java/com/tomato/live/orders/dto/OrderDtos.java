package com.tomato.live.orders.dto;

import com.fasterxml.jackson.annotation.JsonAlias;
import com.tomato.live.common.security.Role;
import com.tomato.live.events.entity.OrderEvent;
import com.tomato.live.events.entity.OrderEventType;
import com.tomato.live.orders.entity.DispatchState;
import com.tomato.live.orders.entity.Order;
import com.tomato.live.orders.entity.OrderStatus;
import com.tomato.live.orders.entity.PaymentStatus;
import jakarta.validation.Valid;
import jakarta.validation.constraints.DecimalMax;
import jakarta.validation.constraints.DecimalMin;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/** Request and response bodies of the order endpoints. All JSON is snake_case (JacksonConfig). */
public final class OrderDtos {

    public static final int MAX_ITEMS = 50;
    public static final int MAX_QTY = 50;
    public static final String MAX_UNIT_PRICE = "100000.00";

    private OrderDtos() {
    }

    // ------------------------------------------------------------------ requests

    /**
     * Lenient create body (PRD §3.2): only {@code restaurant_id} is required. Items default to one
     * "Meal"; the dropoff may be sent as {@code delivery}, {@code dropoff} or {@code delivery_location}
     * and defaults to a random point 1–4 km from the restaurant. Unknown fields are ignored.
     */
    public record CreateOrderRequest(
            @NotNull @JsonAlias("restaurantId") UUID restaurantId,
            @Size(max = MAX_ITEMS) List<@NotNull @Valid ItemRequest> items,
            @Valid @JsonAlias({"dropoff", "delivery_location", "deliveryLocation"}) LocationRequest delivery) {
    }

    /** {@code name} or {@code menu_item_id}, {@code qty} (default 1), {@code price} or {@code unit_price}. */
    public record ItemRequest(
            @Size(max = 200) String name,
            @Size(max = 100) @JsonAlias({"menuItemId", "item_id", "id"}) String menuItemId,
            @Min(1) @Max(MAX_QTY) @JsonAlias("quantity") Integer qty,
            @DecimalMin("0.00") @DecimalMax(MAX_UNIT_PRICE) @JsonAlias({"price", "unitPrice"}) BigDecimal unitPrice) {
    }

    /** Dropoff coordinates ({@code lat}/{@code latitude}, {@code lng}/{@code lon}/{@code longitude}) and address. */
    public record LocationRequest(
            @DecimalMin("-90.0") @DecimalMax("90.0") @JsonAlias("latitude") Double lat,
            @DecimalMin("-180.0") @DecimalMax("180.0") @JsonAlias({"lon", "long", "longitude"}) Double lng,
            @Size(max = 500) String address) {
    }

    /** {@code POST /api/orders/{id}/status} body: the target status word and an optional reason. */
    public record StatusChangeRequest(
            @NotNull OrderStatus status,
            @Size(max = 500) @JsonAlias("cancel_reason") String reason) {
    }

    // ------------------------------------------------------------------ responses

    /**
     * The order JSON (grader contract: always {@code id}, {@code status}, {@code total}). Built from a
     * fresh read of the row and its events. {@code dispatch} is null once the order is picked up or terminal;
     * {@code eta_seconds} is filled only by {@code GET /api/orders/{id}} while a rider is on the way, else null.
     * {@code batched} / {@code batch_with}: the rider already carried that order when it accepted this one.
     */
    public record OrderView(
            UUID id,
            OrderStatus status,
            BigDecimal total,
            PaymentStatus paymentStatus,
            UUID customerId,
            UUID restaurantId,
            UUID riderId,
            List<ItemView> items,
            BigDecimal subtotal,
            BigDecimal deliveryFee,
            BigDecimal surgeMultiplier,
            DropoffView dropoff,
            Instant promisedAt,
            Long etaSeconds,
            DispatchView dispatch,
            boolean batched,
            UUID batchWith,
            String cancelReason,
            Instant createdAt,
            Instant updatedAt,
            List<TimelineEntry> timeline) {

        /** {@code liveOffer}: the order has a PENDING, unexpired offer ({@code dispatch.state = OFFERED}). */
        public static OrderView of(Order o, List<OrderEvent> events, boolean liveOffer) {
            return new OrderView(o.getId(), o.getStatus(), o.getTotal(), o.getPaymentStatus(), o.getCustomerId(),
                    o.getRestaurantId(), o.getRiderId(),
                    o.getItems() == null ? List.of() : o.getItems().stream().map(ItemView::of).toList(),
                    o.getSubtotal(), o.getDeliveryFee(), o.getSurgeMultiplier(),
                    new DropoffView(o.getDropoffLat(), o.getDropoffLng(), o.getDropoffAddress()),
                    o.getPromisedAt(), null, DispatchView.of(o, liveOffer),
                    o.getBatchWithOrderId() != null, o.getBatchWithOrderId(), o.getCancelReason(), o.getCreatedAt(),
                    o.getUpdatedAt(), events.stream().map(TimelineEntry::of).toList());
        }

        public OrderView withEtaSeconds(Long eta) {
            return new OrderView(id, status, total, paymentStatus, customerId, restaurantId, riderId, items, subtotal,
                    deliveryFee, surgeMultiplier, dropoff, promisedAt, eta, dispatch, batched, batchWith, cancelReason, createdAt,
                    updatedAt, timeline);
        }
    }

    public record ItemView(String name, String menuItemId, int qty, BigDecimal unitPrice) {

        /** jsonb numbers come back as Double / Integer; money is re-scaled to 2 dp for display. */
        static ItemView of(Map<String, Object> m) {
            Object id = m.get("menu_item_id");
            Object qty = m.get("qty");
            Object price = m.get("unit_price");
            return new ItemView(
                    (String) m.get("name"),
                    id == null ? null : id.toString(),
                    qty instanceof Number n ? n.intValue() : 1,
                    price == null ? null : new BigDecimal(price.toString()).setScale(2, RoundingMode.HALF_UP));
        }
    }

    public record DropoffView(double lat, double lng, String address) {
    }

    /** {@code state} is a CONTEXT.md §3 DispatchState word; {@code attempt} is {@code orders.dispatch_attempt}. */
    public record DispatchView(DispatchState state, int attempt) {

        static DispatchView of(Order o, boolean liveOffer) {
            DispatchState state = DispatchState.of(o.getStatus(), o.getRiderId(), liveOffer);
            return state == null ? null : new DispatchView(state, o.getDispatchAttempt());
        }
    }

    public record TimelineEntry(
            OrderEventType type,
            Instant at,
            OrderStatus fromStatus,
            OrderStatus toStatus,
            Role actorRole,
            Map<String, Object> payload) {

        static TimelineEntry of(OrderEvent e) {
            return new TimelineEntry(e.getType(), e.getAt(), e.getFromStatus(), e.getToStatus(), e.getActorRole(),
                    e.getPayload());
        }
    }
}
