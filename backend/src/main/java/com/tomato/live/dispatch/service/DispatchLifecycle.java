package com.tomato.live.dispatch.service;

import com.tomato.live.common.security.AuthUser;
import com.tomato.live.dispatch.repository.DispatchQueue;
import com.tomato.live.dispatch.repository.OfferRepository;
import com.tomato.live.dispatch.repository.OfferRepository.SettledOffer;
import com.tomato.live.events.entity.OrderEventType;
import com.tomato.live.events.service.OrderEventLog;
import com.tomato.live.orders.entity.OrderStatus;
import com.tomato.live.orders.repository.OrderRepository;
import com.tomato.live.orders.service.OrderStatusChanged;
import com.tomato.live.riders.repository.LocationStore;
import com.tomato.live.riders.repository.RiderRepository;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.event.TransactionPhase;
import org.springframework.transaction.event.TransactionalEventListener;

/**
 * What dispatch does when an order changes status (CONTEXT.md §6, D13).
 * <ul>
 *   <li>{@link #afterTransition}: DB follow-ups INSIDE the status-change transaction, right after the conditional
 *       order UPDATE (the order row is locked by it, so the lock order order → offer → rider holds). CANCELLED: the
 *       PENDING offer → CANCELLED + its reserved slot back + {@code OFFER_CANCELLED}; an assigned rider gets its
 *       active slot back + {@code RIDER_RELEASED}. DELIVERED: the rider's active slot back + {@code RIDER_RELEASED}.
 *       The {@code rider:{id}:orders} SREM runs after commit (a lost SREM is fixed by the periodic
 *       {@code rider:{id}:orders} repair, {@link DispatchMaintenance#repairRiderOrdersOnce}).</li>
 *   <li>{@link #onStatusChanged}: AFTER_COMMIT, Redis only: XADD the dispatch job when the order became READY
 *       ({@link DispatchEnqueuer}: skipped while the Redis breaker is not CLOSED). A skipped or failed XADD is logged
 *       and repaired by the reconciler (the order stays READY without a rider).</li>
 * </ul>
 * Capacity is only released for a rider that really holds the order through an ACCEPTED offer, so an order whose
 * rider was set some other way (admin fixture) never decrements a counter it never incremented.
 */
@Service
public class DispatchLifecycle {

    private static final Logger log = LoggerFactory.getLogger(DispatchLifecycle.class);

    private final OrderRepository orders;
    private final OfferRepository offers;
    private final RiderRepository riders;
    private final OrderEventLog eventLog;
    private final LocationStore locations;
    private final DispatchEnqueuer enqueuer;
    private final DispatchMetrics metrics;

    public DispatchLifecycle(OrderRepository orders, OfferRepository offers, RiderRepository riders,
                             OrderEventLog eventLog, LocationStore locations, DispatchEnqueuer enqueuer,
                             DispatchMetrics metrics) {
        this.orders = orders;
        this.offers = offers;
        this.riders = riders;
        this.eventLog = eventLog;
        this.locations = locations;
        this.enqueuer = enqueuer;
        this.metrics = metrics;
    }

    /**
     * Called by {@code OrderService.changeStatus} right after a successful conditional status UPDATE, in the same
     * transaction. The rider is re-read here, after that UPDATE (which holds the order row lock): the caller's
     * earlier unlocked read may predate an accept that committed just before the UPDATE, and using it would leak
     * the rider's slot.
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public void afterTransition(UUID orderId, OrderStatus from, OrderStatus to, AuthUser actor) {
        if (to != OrderStatus.CANCELLED && to != OrderStatus.DELIVERED) {
            return;
        }
        UUID riderId = orders.lockForDispatch(orderId).map(OrderRepository.LockedOrder::getRiderId).orElse(null);
        if (to == OrderStatus.CANCELLED) {
            cancelPendingOffer(orderId, actor);
            if (riderId != null) {
                releaseRider(orderId, riderId, to, actor);
            }
        } else if (to == OrderStatus.DELIVERED && riderId != null) {
            releaseRider(orderId, riderId, to, actor);
        }
    }

    /** AFTER_COMMIT (Redis only): the order became READY → enqueue its first dispatch job. */
    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT)
    public void onStatusChanged(OrderStatusChanged event) {
        if (event.to() != OrderStatus.READY) {
            return;
        }
        // Called directly: a synchronization registered while after-commit callbacks run would never fire. One
        // bounded call (skipped while the breaker is not CLOSED), never throws; the reconciler repairs a lost job.
        enqueuer.enqueueNow(List.of(event.orderId()), DispatchQueue.Trigger.READY);
    }

    private void cancelPendingOffer(UUID orderId, AuthUser actor) {
        List<SettledOffer> cancelled = offers.cancelPendingForOrder(orderId);
        for (SettledOffer offer : cancelled) {
            if (riders.releaseReservation(offer.getRiderId()) != 1) {
                log.warn("event=offer_release_mismatch rider_id={} offer_id={} counter=pending_offers",
                        offer.getRiderId(), offer.getId());
            }
            Map<String, Object> payload = new LinkedHashMap<>();
            payload.put("offer_id", offer.getId());
            payload.put("rider_id", offer.getRiderId());
            eventLog.append(orderId, OrderEventType.OFFER_CANCELLED, payload, actor);
            log.info("event=offer_cancelled order_id={} offer_id={} rider_id={}", orderId, offer.getId(),
                    offer.getRiderId());
        }
        if (!cancelled.isEmpty()) {
            int n = cancelled.size();
            AfterCommit.run("metrics_failed", "metric=offers_cancelled", () -> metrics.offersCancelled(n));
        }
    }

    private void releaseRider(UUID orderId, UUID riderId, OrderStatus to, AuthUser actor) {
        AfterCommit.run("rider_orders_remove_failed", "rider_id=" + riderId + " order_id=" + orderId,
                () -> locations.removeActiveOrder(riderId, orderId));
        List<UUID> accepted = offers.findAcceptedOfferId(orderId, riderId);
        if (accepted.isEmpty()) {
            log.info("event=rider_release_skipped order_id={} rider_id={} reason=no_accepted_offer", orderId, riderId);
            return;
        }
        if (riders.releaseActive(riderId) != 1) {
            log.warn("event=rider_release_mismatch rider_id={} order_id={} counter=active_load", riderId, orderId);
        }
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("rider_id", riderId);
        payload.put("offer_id", accepted.getFirst());
        payload.put("reason", to.name());
        eventLog.append(orderId, OrderEventType.RIDER_RELEASED, payload, actor);
        log.info("event=rider_released order_id={} rider_id={} reason={}", orderId, riderId, to);
    }
}
