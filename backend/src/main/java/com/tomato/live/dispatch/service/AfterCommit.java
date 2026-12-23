package com.tomato.live.dispatch.service;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/**
 * The one helper for post-commit side effects of dispatch (CLAUDE.md §4, D13): runs a Redis-only action after the
 * current transaction commits, or at once when no transaction is active. Never throws: the change is already
 * committed, so a failure is logged ({@code event=<failureEvent>} plus the context) and left to a repair path: the
 * dispatch reconciler (lost XADD / retry), the {@code rider:{id}:orders} repair (lost SADD / SREM,
 * {@link DispatchMaintenance#repairRiderOrdersOnce}), the presence sweeper / reconcile.
 * <p>
 * What Spring does (spring-tx 7.1, {@code AbstractPlatformTransactionManager.processCommit}): {@code doCommit} →
 * {@code afterCommit} callbacks → {@code afterCompletion} callbacks → {@code cleanupAfterCompletion}, which closes
 * the EntityManager. Spring's {@code HibernateJpaVendorAdapter} sets
 * {@code hibernate.connection.handling_mode=DELAYED_ACQUISITION_AND_HOLD}, so the JDBC connection goes back to the
 * Hikari pool only in that cleanup: during {@code afterCommit} AND {@code afterCompletion} the request still holds
 * its pooled connection ({@code afterCompletion} would not release it sooner, and it also runs on rollback).
 * Therefore:
 * <ul>
 *   <li>Code that owns its transaction through a {@code TransactionTemplate} (expiry sweeper, dispatch round, accept,
 *       decline) calls this helper AFTER {@code execute} returned: no transaction is active any more, the connection
 *       is back in the pool, and the action runs at once.</li>
 *   <li>Inside {@code @Transactional} methods (status change) the action really runs in {@code afterCommit}: it must
 *       be ONE bounded Redis call (300 ms command timeout, and the dispatch enqueues skip the call entirely while the
 *       Redis breaker is not CLOSED, see {@link DispatchEnqueuer}).</li>
 * </ul>
 */
final class AfterCommit {

    private static final Logger log = LoggerFactory.getLogger(AfterCommit.class);

    private AfterCommit() {
    }

    static void run(String failureEvent, String context, Runnable action) {
        Runnable safe = () -> {
            try {
                action.run();
            } catch (RuntimeException e) {
                log.warn("event={} {} type={}", failureEvent, context, e.getClass().getSimpleName());
            }
        };
        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCommit() {
                    safe.run();
                }
            });
        } else {
            safe.run();
        }
    }
}
