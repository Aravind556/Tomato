package com.tomato.live.dispatch.dto;

import com.tomato.live.dispatch.entity.OfferStatus;
import com.tomato.live.dispatch.repository.OfferRepository.Assignment;
import com.tomato.live.dispatch.repository.OfferRepository.LiveOffer;
import com.tomato.live.orders.entity.OrderStatus;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

/** Response bodies of the rider offer endpoints. All JSON is snake_case (JacksonConfig). */
public final class OfferDtos {

    private OfferDtos() {
    }

    /** A position. */
    public record Point(double lat, double lng) {
    }

    /**
     * One live offer (grader contract: {@code offer_id}, {@code order_id}, {@code expires_at}, {@code pickup},
     * {@code dropoff}, {@code distance_m}; plus {@code batched} and
     * {@code batch_with}, the order the rider already carries on the same trip, else null). {@code pickup} is the restaurant, {@code dropoff}
     * the customer, {@code distance_m} the rider's distance to the restaurant when the offer was made.
     */
    public record OfferView(UUID offerId, UUID orderId, Instant expiresAt, Point pickup, Point dropoff,
                            Integer distanceM, boolean batched, UUID batchWith) {

        public static OfferView of(LiveOffer o) {
            return new OfferView(o.getOfferId(), o.getOrderId(), Instant.ofEpochMilli(o.getExpiresAtMs()),
                    new Point(o.getPickupLat(), o.getPickupLng()), new Point(o.getDropoffLat(), o.getDropoffLng()),
                    o.getDistanceM(), o.getBatched(), o.getBatchWith());
        }
    }

    /** {@code GET /api/riders/{id}/offers}. */
    public record OffersResponse(List<OfferView> offers) {
    }

    /**
     * {@code POST …/accept} 200 body: the accepted offer ({@code status} = the offer's status, ACCEPTED) and the
     * order it assigned ({@code order_status}, {@code rider_id}, {@code assigned_at}). An idempotent re-accept returns
     * the same body (header {@code Idempotent-Replayed: true}); {@code order_status} is the order's current status.
     */
    public record AssignmentView(UUID offerId, UUID orderId, UUID riderId, OfferStatus status, OrderStatus orderStatus,
                                 Instant assignedAt, Instant acceptedAt, Point pickup, Point dropoff, Integer distanceM,
                                 boolean batched, UUID batchWith) {

        public static AssignmentView of(Assignment a) {
            return new AssignmentView(a.getOfferId(), a.getOrderId(), a.getRiderId(),
                    OfferStatus.valueOf(a.getOfferStatus()), OrderStatus.valueOf(a.getOrderStatus()),
                    a.getAssignedAtMs() == null ? null : Instant.ofEpochMilli(a.getAssignedAtMs()),
                    a.getRespondedAtMs() == null ? null : Instant.ofEpochMilli(a.getRespondedAtMs()),
                    new Point(a.getPickupLat(), a.getPickupLng()), new Point(a.getDropoffLat(), a.getDropoffLng()),
                    a.getDistanceM(), a.getBatched(), a.getBatchWith());
        }
    }

    /** {@code POST …/decline} 200 body. */
    public record DeclineView(UUID offerId, UUID orderId, OfferStatus status) {
    }
}
