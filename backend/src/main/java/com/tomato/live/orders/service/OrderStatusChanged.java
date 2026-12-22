package com.tomato.live.orders.service;

import com.tomato.live.orders.entity.OrderStatus;
import java.util.UUID;

/**
 * Spring application event published inside the status-change transaction (D13, CONTEXT.md §6).
 * <ul>
 *   <li>DB follow-ups are NOT done by listeners of this event. They run inside the status-change
 *       transaction, right after the conditional order UPDATE (order row already locked, so the lock
 *       order order → offer → rider holds): cancel the PENDING offer, release {@code pending_offers} /
 *       {@code active_load}, append {@code RIDER_RELEASED} (step 5).</li>
 *   <li>Listeners use {@code @TransactionalEventListener(phase = AFTER_COMMIT)} and do Redis work only:
 *       XADD {@code dispatch:jobs} when the order becomes READY (step 5), PUBLISH {@code order:{id}} for
 *       SSE (step 6), SREM. No DB writes and no {@code REQUIRES_NEW} transactions in AFTER_COMMIT.</li>
 * </ul>
 */
public record OrderStatusChanged(UUID orderId, OrderStatus from, OrderStatus to) {
}
