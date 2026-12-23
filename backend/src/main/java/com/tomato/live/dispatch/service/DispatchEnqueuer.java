package com.tomato.live.dispatch.service;

import com.tomato.live.common.redis.RedisCircuitBreaker;
import com.tomato.live.dispatch.repository.DispatchQueue;
import com.tomato.live.dispatch.repository.DispatchQueue.Trigger;
import java.time.Duration;
import java.util.Collection;
import java.util.List;
import java.util.Locale;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

/**
 * Post-commit dispatch side effects (XADD jobs, schedule retries) with the outage rules of the step-5 review:
 * <ul>
 *   <li>Runs after the change committed ({@link AfterCommit}; at once when no transaction is active, which is how
 *       the {@code TransactionTemplate} callers use it, after {@code execute} returned and the connection is back in
 *       the pool).</li>
 *   <li>A batch of orders (an expiry batch) is ONE script call ({@link DispatchQueue#enqueueAll}).</li>
 *   <li>While the Redis breaker is not CLOSED the call is skipped entirely (no probe, no 300 ms wait while a
 *       caller may still hold a JDBC connection): the reconciler re-enqueues those orders once Redis is back.</li>
 *   <li>Never throws. A skipped or failed batch logs ONE WARN with the number of jobs and the length of the streak
 *       ({@code event=dispatch_enqueue_failed jobs=N … consecutive_failures=K fallback=reconciler}, no stack); the
 *       first success after a streak logs one INFO {@code event=dispatch_enqueue_recovered}.</li>
 * </ul>
 */
@Component
public class DispatchEnqueuer {

    private static final Logger log = LoggerFactory.getLogger(DispatchEnqueuer.class);

    private final DispatchQueue queue;
    private final RedisCircuitBreaker breaker;
    private final AtomicInteger consecutiveFailures = new AtomicInteger();

    public DispatchEnqueuer(DispatchQueue queue, RedisCircuitBreaker breaker) {
        this.queue = queue;
        this.breaker = breaker;
    }

    /** XADD one job per order after commit (one script call for the whole collection). */
    public void enqueueAfterCommit(Collection<UUID> orderIds, Trigger trigger) {
        if (orderIds.isEmpty()) {
            return;
        }
        List<UUID> ids = List.copyOf(orderIds);
        AfterCommit.run("dispatch_enqueue_failed", "trigger=" + trigger, () -> enqueueNow(ids, trigger));
    }

    /** {@link #enqueueAfterCommit} for one order. */
    public void enqueueAfterCommit(UUID orderId, Trigger trigger) {
        enqueueAfterCommit(List.of(orderId), trigger);
    }

    /** Schedules the next round of {@code orderId} after commit ({@code dispatch:delayed}). */
    public void scheduleRetryAfterCommit(UUID orderId, Duration delay) {
        AfterCommit.run("dispatch_schedule_failed", "order_id=" + orderId,
                () -> attempt(1, "RETRY", orderId, () -> queue.scheduleRetry(orderId, delay)));
    }

    /**
     * Enqueues now (the caller is already past its commit, e.g. an AFTER_COMMIT listener). Returns true when the jobs
     * were added; false when skipped (breaker not CLOSED) or failed (logged).
     */
    public boolean enqueueNow(Collection<UUID> orderIds, Trigger trigger) {
        if (orderIds.isEmpty()) {
            return true;
        }
        UUID first = orderIds.iterator().next();
        return attempt(orderIds.size(), trigger.name(), first, () -> queue.enqueueAll(orderIds, trigger));
    }

    int consecutiveFailures() {
        return consecutiveFailures.get();
    }

    private boolean attempt(int jobs, String trigger, UUID firstOrderId, Runnable call) {
        RedisCircuitBreaker.State state = breaker.state();
        if (state != RedisCircuitBreaker.State.CLOSED) {
            warn(jobs, trigger, firstOrderId, "breaker_" + state.name().toLowerCase(Locale.ROOT));
            return false;
        }
        try {
            call.run();
        } catch (RuntimeException e) {
            warn(jobs, trigger, firstOrderId, e.getClass().getSimpleName());
            return false;
        }
        int after = consecutiveFailures.getAndSet(0);
        if (after > 0) {
            log.info("event=dispatch_enqueue_recovered after_failures={}", after);
        }
        return true;
    }

    private void warn(int jobs, String trigger, UUID firstOrderId, String reason) {
        int n = consecutiveFailures.incrementAndGet();
        log.warn("event=dispatch_enqueue_failed jobs={} trigger={} first_order_id={} reason={} consecutive_failures={} "
                + "fallback=reconciler", jobs, trigger, firstOrderId, reason, n);
    }
}
