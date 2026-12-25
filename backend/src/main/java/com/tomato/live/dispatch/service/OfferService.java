package com.tomato.live.dispatch.service;

import com.tomato.live.common.error.ApiException;
import com.tomato.live.common.error.ErrorCode;
import com.tomato.live.common.security.AuthUser;
import com.tomato.live.common.security.Role;
import com.tomato.live.dispatch.dto.OfferDtos.AssignmentView;
import com.tomato.live.dispatch.dto.OfferDtos.DeclineView;
import com.tomato.live.dispatch.dto.OfferDtos.OfferView;
import com.tomato.live.dispatch.entity.Offer;
import com.tomato.live.dispatch.entity.OfferStatus;
import com.tomato.live.dispatch.repository.DispatchQueue;
import com.tomato.live.dispatch.repository.OfferRepository;
import com.tomato.live.dispatch.repository.OfferRepository.OfferState;
import com.tomato.live.events.entity.OrderEventType;
import com.tomato.live.events.service.OrderEventLog;
import com.tomato.live.orders.entity.OrderStatus;
import com.tomato.live.orders.repository.OrderRepository;
import com.tomato.live.orders.repository.OrderRepository.LockedOrder;
import com.tomato.live.riders.repository.LocationStore;
import com.tomato.live.riders.repository.RiderRepository;
import com.tomato.live.tracking.service.TrackingPublisher;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * The rider side of offers: list, accept, decline (PRD §3.2 / §3.5). Every route is "rider self": role RIDER and
 * {@code token.sub == {id}}, else 403. An offer of another rider (or an unknown id) is 404, so a rider cannot probe
 * other riders' offers.
 * <p>
 * Accept transaction (lock order order → offer → rider, CONTEXT.md §5): lock the order ({@code FOR NO KEY UPDATE}) →
 * {@code UPDATE offers SET status='ACCEPTED' … WHERE id AND rider_id AND status='PENDING' AND expires_at >
 * statement_timestamp()} → rider {@code pending_offers - 1, active_load + 1} → {@code UPDATE orders SET rider_id …
 * WHERE rider_id IS NULL AND status='READY'}; any 0-row step after the offer rolls everything back with a 409.
 * The offer UPDATE and the expiry sweeper's UPDATE race on the offer row with complementary predicates on the same
 * DB clock, so exactly one of them wins. A late accept commits an {@code OFFER_LATE_ACCEPT_REJECTED} event and then
 * answers 409 {@code OFFER_EXPIRED} (the throw happens after commit, so the evidence is kept), which is why accept
 * uses a {@link TransactionTemplate} instead of {@code @Transactional}. The controller calls it through
 * {@code DbRetry.critical("offer_accept", …)} (D14): each attempt is a fresh transaction.
 */
@Service
public class OfferService {

    private static final Logger log = LoggerFactory.getLogger(OfferService.class);

    /** {@code replayed}: the offer was already accepted by this rider (idempotent re-accept, nothing changed). */
    public record AcceptResult(AssignmentView assignment, boolean replayed) {
    }

    /**
     * Outcome of the accept transaction: accepted (maybe replayed) or late (event committed, 409 after commit).
     * {@code assignedOrderId}: set only for a fresh assignment (SADD {@code rider:{id}:orders} after the tx).
     */
    private record AcceptTx(AssignmentView assignment, boolean replayed, Map<String, Object> lateDetails,
                            UUID assignedOrderId) {
    }

    /** Outcome of the decline transaction; {@code declinedNow}: this call declined it (re-enqueue after the tx). */
    private record DeclineTx(DeclineView view, boolean declinedNow) {
    }

    private final OfferRepository offers;
    private final OrderRepository orders;
    private final RiderRepository riders;
    private final OrderEventLog eventLog;
    private final LocationStore locations;
    private final DispatchEnqueuer enqueuer;
    private final TransactionTemplate tx;
    private final DispatchMetrics metrics;
    private final TrackingPublisher tracking;

    public OfferService(OfferRepository offers, OrderRepository orders, RiderRepository riders, OrderEventLog eventLog,
                        LocationStore locations, DispatchEnqueuer enqueuer, TransactionTemplate tx,
                        DispatchMetrics metrics, TrackingPublisher tracking) {
        this.offers = offers;
        this.orders = orders;
        this.riders = riders;
        this.eventLog = eventLog;
        this.locations = locations;
        this.enqueuer = enqueuer;
        this.tx = tx;
        this.metrics = metrics;
        this.tracking = tracking;
    }

    // ------------------------------------------------------------------ list

    /** The rider's PENDING offers that have not expired (DB clock). */
    @Transactional(readOnly = true)
    public List<OfferView> liveOffers(AuthUser caller, UUID riderId) {
        requireSelf(caller, riderId);
        return offers.findLiveForRider(riderId).stream().map(OfferView::of).toList();
    }

    // ------------------------------------------------------------------ accept

    public AcceptResult accept(AuthUser caller, UUID riderId, UUID offerId) {
        requireSelf(caller, riderId);
        AcceptTx result = Objects.requireNonNull(tx.execute(status -> acceptInTx(caller, riderId, offerId)));
        if (result.lateDetails() != null) {
            metrics.lateAccept();
            throw new ApiException(ErrorCode.OFFER_EXPIRED, "The offer expired before it was accepted",
                    result.lateDetails());
        }
        if (result.assignedOrderId() != null) {
            // after execute: committed and the JDBC connection is back in the pool (AfterCommit class doc)
            UUID orderId = result.assignedOrderId();
            AfterCommit.run("rider_orders_add_failed", "rider_id=" + riderId + " order_id=" + orderId,
                    () -> locations.addActiveOrder(riderId, orderId));
            tracking.riderAssigned(orderId, riderId); // step 6: SSE `assigned`; best-effort, never throws
        }
        if (!result.replayed()) {
            metrics.offerAccepted();
        }
        return new AcceptResult(result.assignment(), result.replayed());
    }

    private AcceptTx acceptInTx(AuthUser caller, UUID riderId, UUID offerId) {
        Offer offer = ownOffer(riderId, offerId);
        UUID orderId = offer.getOrderId();
        LockedOrder order = orders.lockForDispatch(orderId)
                .orElseThrow(() -> notAvailable(orderId, offerId, null));

        if (offers.accept(offerId, riderId) == 1) {
            if (riders.moveReservationToActive(riderId) != 1) {
                // the reservation made with the offer is missing (counters drifted): refuse, roll back
                throw new ApiException(ErrorCode.RIDER_AT_CAPACITY, "Rider has no free slot for this order",
                        Map.of("rider_id", riderId, "offer_id", offerId));
            }
            if (orders.assignRider(orderId, riderId, offerId) != 1) {
                throw notAvailable(orderId, offerId, order.getStatus());
            }
            Map<String, Object> payload = new LinkedHashMap<>();
            payload.put("offer_id", offerId);
            payload.put("rider_id", riderId);
            eventLog.append(orderId, OrderEventType.OFFER_ACCEPTED, payload, caller);
            eventLog.append(orderId, OrderEventType.RIDER_ASSIGNED, payload, caller);
            log.info("event=offer_accepted order_id={} offer_id={} rider_id={}", orderId, offerId, riderId);
            return new AcceptTx(assignment(offerId), false, null, orderId);
        }

        // 0 rows: read the offer as it is now and answer precisely
        OfferState state = offers.findState(offerId).orElseThrow(() -> notFound(offerId));
        switch (OfferStatus.valueOf(state.getStatus())) {
            case ACCEPTED -> {
                if (!riderId.equals(order.getRiderId()) || OrderStatus.CANCELLED.name().equals(order.getStatus())) {
                    throw notAvailable(orderId, offerId, order.getStatus());
                }
                log.info("event=offer_accept_replayed order_id={} offer_id={} rider_id={}", orderId, offerId, riderId);
                return new AcceptTx(assignment(offerId), true, null, null);
            }
            case PENDING, EXPIRED -> {
                // PENDING with 0 rows = past expires_at (the sweeper has not settled it yet)
                Map<String, Object> payload = new LinkedHashMap<>();
                payload.put("offer_id", offerId);
                payload.put("rider_id", riderId);
                payload.put("expires_at", Instant.ofEpochMilli(state.getExpiresAtMs()).toString());
                payload.put("late_by_ms", Math.max(0, state.getLateByMs()));
                eventLog.append(orderId, OrderEventType.OFFER_LATE_ACCEPT_REJECTED, payload, caller);
                log.info("event=offer_late_accept_rejected order_id={} offer_id={} rider_id={} late_by_ms={}", orderId,
                        offerId, riderId, state.getLateByMs());
                Map<String, Object> details = new LinkedHashMap<>();
                details.put("offer_id", offerId);
                details.put("order_id", orderId);
                details.put("expires_at", payload.get("expires_at"));
                return new AcceptTx(null, false, details, null);
            }
            case DECLINED -> throw notPending(offerId, OfferStatus.DECLINED);
            case CANCELLED -> throw notAvailable(orderId, offerId, order.getStatus());
            default -> throw new IllegalStateException("unknown offer status " + state.getStatus());
        }
    }

    // ------------------------------------------------------------------ decline

    /**
     * PENDING → DECLINED, gives the reserved slot back, {@code OFFER_DECLINED}, and re-enqueues the order after the
     * transaction (the next rider is offered at once; this rider is in the re-offer cooldown). Idempotent: declining
     * a declined offer again returns the same body. Only before {@code expires_at} (DB clock), like accept: a late
     * decline is 409 {@code OFFER_EXPIRED} and the offer is left to the expiry sweeper (never DECLINED after it timed
     * out). A {@link TransactionTemplate} (not {@code @Transactional}) so the re-enqueue runs after the JDBC
     * connection went back to the pool.
     */
    public DeclineView decline(AuthUser caller, UUID riderId, UUID offerId) {
        requireSelf(caller, riderId);
        DeclineTx result = Objects.requireNonNull(tx.execute(status -> declineInTx(caller, riderId, offerId)));
        if (result.declinedNow()) {
            enqueuer.enqueueAfterCommit(result.view().orderId(), DispatchQueue.Trigger.OFFER_DECLINED);
            metrics.offerDeclined();
        }
        return result.view();
    }

    private DeclineTx declineInTx(AuthUser caller, UUID riderId, UUID offerId) {
        Offer offer = ownOffer(riderId, offerId);
        UUID orderId = offer.getOrderId();
        orders.lockForDispatch(orderId).orElseThrow(() -> notAvailable(orderId, offerId, null));
        if (offers.decline(offerId, riderId) == 1) {
            if (riders.releaseReservation(riderId) != 1) {
                log.warn("event=offer_release_mismatch rider_id={} offer_id={} counter=pending_offers", riderId, offerId);
            }
            Map<String, Object> payload = new LinkedHashMap<>();
            payload.put("offer_id", offerId);
            payload.put("rider_id", riderId);
            eventLog.append(orderId, OrderEventType.OFFER_DECLINED, payload, caller);
            log.info("event=offer_declined order_id={} offer_id={} rider_id={}", orderId, offerId, riderId);
            return new DeclineTx(new DeclineView(offerId, orderId, OfferStatus.DECLINED), true);
        }
        OfferState state = offers.findState(offerId).orElseThrow(() -> notFound(offerId));
        OfferStatus status = OfferStatus.valueOf(state.getStatus());
        return switch (status) {
            case DECLINED -> new DeclineTx(new DeclineView(offerId, orderId, OfferStatus.DECLINED), false);
            // PENDING with 0 rows = past expires_at, not settled by the sweeper yet: it expired, it is not declined
            case PENDING, EXPIRED -> {
                log.info("event=offer_late_decline_rejected order_id={} offer_id={} rider_id={} late_by_ms={}",
                        orderId, offerId, riderId, Math.max(0, state.getLateByMs()));
                throw new ApiException(ErrorCode.OFFER_EXPIRED, "The offer has already expired",
                        Map.of("offer_id", offerId, "order_id", orderId));
            }
            default -> throw notPending(offerId, status);
        };
    }

    // ------------------------------------------------------------------ helpers

    /** Rider routes are "rider self" only (PRD §3.1): role RIDER and {@code token.sub == {id}}. */
    static void requireSelf(AuthUser caller, UUID riderId) {
        if (caller.role() != Role.RIDER || !caller.id().equals(riderId)) {
            throw new ApiException(ErrorCode.FORBIDDEN, "Riders can only use their own offers",
                    Map.of("rider_id", riderId));
        }
    }

    /** The offer, if it exists AND belongs to this rider; otherwise 404 (never reveal other riders' offers). */
    private Offer ownOffer(UUID riderId, UUID offerId) {
        return offers.findById(offerId).filter(o -> riderId.equals(o.getRiderId()))
                .orElseThrow(() -> notFound(offerId));
    }

    private AssignmentView assignment(UUID offerId) {
        return offers.findAssignment(offerId).map(AssignmentView::of).orElseThrow(() -> notFound(offerId));
    }

    private static ApiException notFound(UUID offerId) {
        return new ApiException(ErrorCode.NOT_FOUND, "Offer not found", Map.of("offer_id", offerId));
    }

    private static ApiException notPending(UUID offerId, OfferStatus status) {
        return new ApiException(ErrorCode.OFFER_NOT_PENDING, "The offer is no longer pending",
                Map.of("offer_id", offerId, "offer_status", status));
    }

    private static ApiException notAvailable(UUID orderId, UUID offerId, String orderStatus) {
        Map<String, Object> details = new LinkedHashMap<>();
        details.put("order_id", orderId);
        details.put("offer_id", offerId);
        if (orderStatus != null) {
            details.put("order_status", orderStatus);
        }
        return new ApiException(ErrorCode.ORDER_NOT_AVAILABLE, "The order is no longer available", details);
    }
}
