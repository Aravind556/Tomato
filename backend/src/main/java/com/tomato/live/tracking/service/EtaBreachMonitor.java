package com.tomato.live.tracking.service;

import com.tomato.live.common.config.AppProperties;
import com.tomato.live.events.entity.OrderEventType;
import com.tomato.live.events.service.OrderEventLog;
import com.tomato.live.orders.repository.OrderRepository;
import com.tomato.live.orders.repository.OrderRepository.BreachedOrder;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnBooleanProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Writes one {@code ETA_BREACHED} event per order that is still unfinished after its {@code promised_at} (PRD §3.10a;
 * read by AI support, step 10). Postgres only, so it keeps running during a Redis outage.
 */
@Component
@ConditionalOnBooleanProperty(name = "app.workers.enabled", matchIfMissing = true)
public class EtaBreachMonitor {

    private static final Logger log = LoggerFactory.getLogger(EtaBreachMonitor.class);

    private final OrderRepository orders;
    private final OrderEventLog eventLog;
    private final TransactionTemplate tx;
    private final int batchSize;

    public EtaBreachMonitor(OrderRepository orders, OrderEventLog eventLog, TransactionTemplate tx,
                            AppProperties properties) {
        this.orders = orders;
        this.eventLog = eventLog;
        this.tx = tx;
        this.batchSize = properties.tracking().etaBreachBatchSize();
    }

    /**
     * {@code fixedRate}, not {@code fixedDelay}: with virtual threads Spring runs all fixed-delay tasks on one shared
     * thread, and waiting for a pooled connection here would hold up the others. Overlapping runs are safe
     * ({@code SKIP LOCKED}).
     */
    @Scheduled(fixedRateString = "${app.tracking.eta-breach-interval:15s}",
            initialDelayString = "${app.tracking.eta-breach-interval:15s}")
    public void tick() {
        try {
            checkOnce();
        } catch (RuntimeException e) {
            log.warn("event=eta_breach_check_failed error={}", e.getClass().getSimpleName()); // the next tick retries
        }
    }

    /** One batch in one transaction: mark the orders and write their events. Returns how many were marked. */
    public int checkOnce() {
        List<BreachedOrder> breached = tx.execute(status -> {
            List<BreachedOrder> marked = orders.markEtaBreached(batchSize);
            for (BreachedOrder order : marked) {
                Map<String, Object> payload = new LinkedHashMap<>();
                payload.put("promised_at", Instant.ofEpochMilli(order.getPromisedAtMs()).toString());
                payload.put("status", order.getStatus());
                payload.put("payment_status", order.getPaymentStatus());
                payload.put("rider_id", order.getRiderId());
                eventLog.append(order.getId(), OrderEventType.ETA_BREACHED, payload, null);
            }
            return marked;
        });
        for (BreachedOrder order : breached) {
            log.info("event=eta_breached order_id={} status={} rider_id={}", order.getId(), order.getStatus(),
                    order.getRiderId());
        }
        return breached.size();
    }
}
