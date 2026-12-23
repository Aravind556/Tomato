package com.tomato.live.dispatch.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.tomato.live.common.config.AppProperties;
import com.tomato.live.common.redis.RedisCircuitBreaker;
import com.tomato.live.common.redis.RedisUnavailableException;
import com.tomato.live.common.security.AuthUser;
import com.tomato.live.dispatch.repository.DispatchQueue;
import com.tomato.live.dispatch.repository.OfferRepository;
import com.tomato.live.dispatch.repository.OfferRepository.SettledOffer;
import com.tomato.live.events.entity.OrderEventType;
import com.tomato.live.events.service.OrderEventLog;
import com.tomato.live.orders.repository.OrderRepository;
import com.tomato.live.riders.repository.LocationStore;
import com.tomato.live.riders.repository.RiderRepository;
import com.tomato.live.riders.repository.RiderRepository.Reservations;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.InOrder;
import org.mockito.Mockito;
import org.slf4j.LoggerFactory;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.context.properties.source.MapConfigurationPropertySource;
import org.springframework.transaction.CannotCreateTransactionException;
import org.springframework.transaction.TransactionStatus;
import org.springframework.transaction.support.TransactionCallback;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * The periodic dispatch tasks with mocked repositories, queue and breaker: what each tick does, which ticks are
 * gated on the Redis breaker (the expiry sweeper is Postgres-only and must keep running during a Redis outage), and
 * how an expiry batch releases reservations and re-enqueues orders. Deterministic counterpart of the ITs, where the
 * background workers may do the work first.
 */
class DispatchMaintenanceTest {

    private final OfferRepository offers = mock(OfferRepository.class);
    private final RiderRepository riders = mock(RiderRepository.class);
    private final OrderRepository orders = mock(OrderRepository.class);
    private final OrderEventLog eventLog = mock(OrderEventLog.class);
    private final DispatchQueue queue = mock(DispatchQueue.class);
    private final LocationStore locations = mock(LocationStore.class);
    private final RedisCircuitBreaker breaker = mock(RedisCircuitBreaker.class);
    /** True while the mocked TransactionTemplate runs a callback ("inside the transaction"). */
    private final AtomicBoolean inTx = new AtomicBoolean();
    private final TransactionTemplate tx = mock(TransactionTemplate.class);
    private final DispatchMetrics metrics = new DispatchMetrics();
    private DispatchMaintenance maintenance;
    private AppProperties.Dispatch config;

    private record Settled(UUID getId, UUID getOrderId, UUID getRiderId, long getExpiresAtMs) implements SettledOffer {
    }

    private record Reserved(UUID getId, int getPendingOffers) implements Reservations {
    }

    private static Settled expired(UUID order, UUID rider) {
        return new Settled(UUID.randomUUID(), order, rider, 1_700_000_000_000L);
    }

    @BeforeEach
    @SuppressWarnings("unchecked")
    void setUp() {
        Map<String, String> map = baseMap();
        maintenance = maintenance(map);
        when(tx.execute(any())).thenAnswer(inv -> {
            inTx.set(true);
            try {
                return ((TransactionCallback<Object>) inv.getArgument(0)).doInTransaction(mock(TransactionStatus.class));
            } finally {
                inTx.set(false);
            }
        });
        when(breaker.state()).thenReturn(RedisCircuitBreaker.State.CLOSED);
        when(riders.lockReservations(anyString())).thenReturn(List.of());
    }

    private static Map<String, String> baseMap() {
        Map<String, String> map = new HashMap<>();
        map.put("app.jwt.secret", "a-real-jwt-secret-0123456789abcdefghijklmnop");
        map.put("app.webhook.secret", "whsec_test");
        map.put("app.admin.email", "admin@tomato.local");
        map.put("app.admin.password", "pw");
        return map;
    }

    private DispatchMaintenance maintenance(Map<String, String> map) {
        AppProperties properties = new Binder(new MapConfigurationPropertySource(map))
                .bind("app", AppProperties.class).get();
        config = properties.dispatch();
        return new DispatchMaintenance(offers, riders, orders, eventLog, queue, new DispatchEnqueuer(queue, breaker),
                locations, breaker, tx, metrics, properties);
    }

    @Test
    void theExpirySweeperRunsWhileTheRedisBreakerIsOpenAndTheRedisTasksSkip() {
        when(breaker.state()).thenReturn(RedisCircuitBreaker.State.OPEN);
        UUID order = UUID.randomUUID();
        UUID rider = UUID.randomUUID();
        when(offers.expireDue(anyInt())).thenReturn(List.of(expired(order, rider)));

        assertThat(maintenance.expiryTick()).isEqualTo(DispatchMaintenance.TickOutcome.RAN);
        verify(offers).expireDue(config.expiryBatchSize());
        verify(riders).releaseReservations("{" + rider + "}");
        verify(eventLog).append(eq(order), eq(OrderEventType.OFFER_EXPIRED), any(), isNull(AuthUser.class));
        // review item 5: no Redis call at all while the breaker is not CLOSED (the reconciler re-enqueues later)
        verify(queue, never()).enqueueAll(any(), any());

        assertThat(maintenance.pollTick()).isEqualTo(DispatchMaintenance.TickOutcome.SKIPPED_REDIS_UNAVAILABLE);
        assertThat(maintenance.reconcileTick()).isEqualTo(DispatchMaintenance.TickOutcome.SKIPPED_REDIS_UNAVAILABLE);
        assertThat(maintenance.riderOrdersRepairTick())
                .isEqualTo(DispatchMaintenance.TickOutcome.SKIPPED_REDIS_UNAVAILABLE);
        verify(queue, never()).moveDue(anyInt());
        verify(queue, never()).reconcile(anyList());
        verify(queue, never()).enqueue(any(), any());
        verify(orders, never()).findDispatchBacklog(anyLong(), anyInt());
        verifyNoInteractions(locations);
    }

    @Test
    void anExpiryBatchReleasesOneSlotPerOfferLogsEachAndReEnqueuesEachOrderOnce() {
        UUID rider1 = UUID.randomUUID();
        UUID rider2 = UUID.randomUUID();
        UUID o1 = UUID.randomUUID();
        UUID o2 = UUID.randomUUID();
        UUID o3 = UUID.randomUUID();
        List<SettledOffer> batch = List.of(expired(o1, rider1), expired(o2, rider1), expired(o3, rider2));
        when(offers.expireDue(anyInt())).thenReturn(batch);
        when(riders.lockReservations(anyString())).thenReturn(List.of(new Reserved(rider1, 2),
                new Reserved(rider2, 1)));

        DispatchMaintenance.ExpiryResult result = maintenance.expireOnce();

        assertThat(result.expired()).isEqualTo(3);
        assertThat(result.orders()).isEqualTo(3);
        // a rider that lost two offers gets two slots back: its id appears once per expired offer
        verify(riders).releaseReservations("{" + rider1 + "," + rider1 + "," + rider2 + "}");
        ArgumentCaptor<Map<String, Object>> payload = payloadCaptor();
        verify(eventLog, times(3)).append(any(UUID.class), eq(OrderEventType.OFFER_EXPIRED), payload.capture(),
                isNull(AuthUser.class));
        assertThat(payload.getAllValues()).allSatisfy(p -> assertThat(p.keySet())
                .containsExactly("offer_id", "rider_id", "expired_at"));
        assertThat(payload.getAllValues().getFirst().get("offer_id")).isEqualTo(batch.getFirst().getId());
        assertThat(payload.getAllValues().getFirst().get("expired_at")).isEqualTo("2023-11-14T22:13:20Z");
        // review item 5: the whole batch in ONE call
        verify(queue, times(1)).enqueueAll(any(), any());
        verify(queue).enqueueAll(List.of(o1, o2, o3), DispatchQueue.Trigger.OFFER_EXPIRED);
        assertThat(metrics.snapshot().offersExpired()).isEqualTo(3);
    }

    /**
     * Review item 5: the re-enqueue runs after the transaction returned (the JDBC connection is back in the pool;
     * Spring's afterCommit would still hold it, see AfterCommit), never inside it.
     */
    @Test
    void theExpiredBatchIsReEnqueuedAfterTheTransactionNotInsideIt() {
        UUID order = UUID.randomUUID();
        when(offers.expireDue(anyInt())).thenReturn(List.of(expired(order, UUID.randomUUID())));
        AtomicBoolean enqueuedInsideTx = new AtomicBoolean(true);
        when(queue.enqueueAll(any(), any())).thenAnswer(inv -> {
            enqueuedInsideTx.set(inTx.get());
            return 1L;
        });

        maintenance.expireOnce();

        verify(queue).enqueueAll(List.of(order), DispatchQueue.Trigger.OFFER_EXPIRED);
        assertThat(enqueuedInsideTx).as("enqueued while the transaction was open").isFalse();
    }

    /**
     * Review item 5: Redis failing while the breaker is still CLOSED: the committed expiry stands, the tick RAN, and the
     * whole batch costs ONE call and ONE WARN line with the job count (not one per order).
     */
    @Test
    void aFailedReEnqueueOfAnExpiredBatchLogsOneWarnWithTheCount() {
        List<SettledOffer> batch = List.of(expired(UUID.randomUUID(), UUID.randomUUID()),
                expired(UUID.randomUUID(), UUID.randomUUID()), expired(UUID.randomUUID(), UUID.randomUUID()));
        when(offers.expireDue(anyInt())).thenReturn(batch, List.of());
        when(queue.enqueueAll(any(), any())).thenThrow(new RedisUnavailableException("dispatch_enqueue", false, 2,
                null));

        List<ILoggingEvent> logged = captureLogs(DispatchEnqueuer.class,
                () -> assertThat(maintenance.expiryTick()).isEqualTo(DispatchMaintenance.TickOutcome.RAN));

        verify(queue, times(1)).enqueueAll(any(), any());
        List<ILoggingEvent> warns = logged.stream()
                .filter(e -> e.getFormattedMessage().startsWith("event=dispatch_enqueue_failed ")).toList();
        assertThat(warns).hasSize(1);
        assertThat(warns.getFirst().getLevel()).isEqualTo(Level.WARN);
        assertThat(warns.getFirst().getThrowableProxy()).isNull();
        assertThat(warns.getFirst().getFormattedMessage()).contains("jobs=3").contains("trigger=OFFER_EXPIRED")
                .contains("fallback=reconciler");
        assertThat(metrics.snapshot().offersExpired()).isEqualTo(3);
    }

    /** Review item 5: HALF_OPEN also skips the call (the batch must never become the breaker's probe). */
    @Test
    void anExpiredBatchIsNotEnqueuedWhileTheBreakerIsHalfOpen() {
        when(breaker.state()).thenReturn(RedisCircuitBreaker.State.HALF_OPEN);
        when(offers.expireDue(anyInt())).thenReturn(List.of(expired(UUID.randomUUID(), UUID.randomUUID())));

        assertThat(maintenance.expireOnce().expired()).isEqualTo(1);

        verify(queue, never()).enqueueAll(any(), any());
    }

    /** Review item 6: batches per tick come from {@code app.dispatch.max-batches-per-tick}. */
    @Test
    void theNumberOfExpiryBatchesPerTickComesFromConfig() {
        Map<String, String> map = baseMap();
        map.put("app.dispatch.max-batches-per-tick", "3");
        map.put("app.dispatch.expiry-batch-size", "1");
        DispatchMaintenance limited = maintenance(map);
        when(offers.expireDue(anyInt())).thenAnswer(inv -> List.of(expired(UUID.randomUUID(), UUID.randomUUID())));

        assertThat(limited.expiryTick()).isEqualTo(DispatchMaintenance.TickOutcome.RAN);

        verify(offers, times(3)).expireDue(1);
    }

    @Test
    void anEmptyExpiryBatchTouchesNothingElse() {
        when(offers.expireDue(anyInt())).thenReturn(List.of());

        assertThat(maintenance.expireOnce().expired()).isZero();

        verify(riders, never()).lockReservations(anyString());
        verify(riders, never()).releaseReservations(anyString());
        verify(queue, never()).enqueueAll(any(), any());
    }

    @Test
    void aFullExpiryBatchIsFollowedByAnotherInTheSameTick() {
        List<SettledOffer> full = new ArrayList<>();
        for (int i = 0; i < config.expiryBatchSize(); i++) {
            full.add(expired(UUID.randomUUID(), UUID.randomUUID()));
        }
        when(offers.expireDue(anyInt())).thenReturn(full, List.of());

        assertThat(maintenance.expiryTick()).isEqualTo(DispatchMaintenance.TickOutcome.RAN);

        verify(offers, times(2)).expireDue(config.expiryBatchSize());
    }

    @Test
    void anExpiryTickThatCannotReachTheDatabaseFailsWithoutEnqueueing() {
        doThrow(new CannotCreateTransactionException("pool exhausted")).when(tx).execute(any());

        assertThat(maintenance.expiryTick()).isEqualTo(DispatchMaintenance.TickOutcome.FAILED);

        verify(queue, never()).enqueueAll(any(), any());
    }

    /**
     * The reconciler hands the whole backlog to ONE script (which skips orders with a waiting retry or a recent job,
     * see {@code dispatch_reconcile.lua} and OfferFlowIT) and counts what it re-enqueued.
     */
    @Test
    void theReconcilerHandsTheBacklogToOneScriptAndCountsWhatItEnqueued() {
        UUID lost1 = UUID.randomUUID();
        UUID waiting = UUID.randomUUID();
        UUID lost2 = UUID.randomUUID();
        when(orders.findDispatchBacklog(anyLong(), anyInt())).thenReturn(List.of(lost1, waiting, lost2));
        when(queue.reconcile(List.of(lost1, waiting, lost2))).thenReturn(new DispatchQueue.ReconcileResult(2, 1, 0));

        assertThat(maintenance.reconcileTick()).isEqualTo(DispatchMaintenance.TickOutcome.RAN);

        verify(orders).findDispatchBacklog(config.reconcileMinAge().toMillis(), config.reconcileBatchSize());
        verify(queue, times(1)).reconcile(anyList());
        verify(queue, never()).enqueue(any(), any());
        assertThat(metrics.snapshot().reconciledJobs()).isEqualTo(2);
    }

    @Test
    void anEmptyBacklogDoesNotCallRedis() {
        when(orders.findDispatchBacklog(anyLong(), anyInt())).thenReturn(List.of());

        assertThat(maintenance.reconcileOnce()).isZero();

        verify(queue, never()).reconcile(anyList());
        verify(queue, never()).enqueue(any(), any());
    }

    // ------------------------------------------------------------------ rider:{id}:orders repair (review item 4)

    private record Held(UUID getOrderId, UUID getRiderId) implements OrderRepository.HeldOrder {
    }

    /**
     * One page: the set of r1 lacks o1 and holds a stale id; r2 has no set but holds o2; r3 holds nothing and has
     * nothing. Missing members are added, stale ones removed, in one call; Redis is read BEFORE Postgres.
     */
    @Test
    void aRepairPageAddsMissingAndRemovesStaleMembers() {
        UUID r1 = UUID.randomUUID();
        UUID r2 = UUID.randomUUID();
        UUID r3 = UUID.randomUUID();
        UUID o1 = UUID.randomUUID();
        UUID o2 = UUID.randomUUID();
        UUID kept = UUID.randomUUID();
        UUID stale = UUID.randomUUID();
        when(riders.findIdsAfter(any(), anyInt())).thenReturn(List.of(r1, r2, r3));
        when(locations.activeOrders(List.of(r1, r2, r3))).thenReturn(Map.of(r1, List.of(kept, stale)));
        when(orders.findHeldByRiders(anyString())).thenReturn(List.of(new Held(o1, r1), new Held(kept, r1),
                new Held(o2, r2)));
        when(locations.repairActiveOrders(any(), any())).thenReturn(new LocationStore.OrdersRepair(2, 1));

        DispatchMaintenance.RepairResult r = maintenance.repairRiderOrdersOnce();

        InOrder order = Mockito.inOrder(locations, orders);
        order.verify(locations).activeOrders(List.of(r1, r2, r3));
        order.verify(orders).findHeldByRiders("{" + r1 + "," + r2 + "," + r3 + "}");
        order.verify(locations).repairActiveOrders(Map.of(r1, List.of(o1), r2, List.of(o2)),
                Map.of(r1, List.of(stale)));
        assertThat(r.ridersScanned()).isEqualTo(3);
        assertThat(r.added()).isEqualTo(2);
        assertThat(r.removed()).isEqualTo(1);
        assertThat(r.wrapped()).as("a short page is the end of the table").isTrue();
        assertThat(metrics.snapshot().riderOrdersRepaired()).isEqualTo(3);
    }

    /** Keyset paging: a full page moves the cursor to its last id; the end of the table starts over from the start. */
    @Test
    void theRepairPagesThroughTheRidersAndStartsOverAtTheEnd() {
        Map<String, String> map = baseMap();
        map.put("app.dispatch.reconcile-batch-size", "2");
        map.put("app.dispatch.max-batches-per-tick", "10");
        DispatchMaintenance paged = maintenance(map);
        UUID a = new UUID(0, 1);
        UUID b = new UUID(0, 2);
        UUID c = new UUID(0, 3);
        UUID first = new UUID(0, 0);
        when(riders.findIdsAfter(first, 2)).thenReturn(List.of(a, b));
        when(riders.findIdsAfter(b, 2)).thenReturn(List.of(c));
        when(locations.activeOrders(anyList())).thenReturn(Map.of());
        when(orders.findHeldByRiders(anyString())).thenReturn(List.of());
        when(locations.repairActiveOrders(any(), any())).thenReturn(new LocationStore.OrdersRepair(0, 0));

        assertThat(paged.riderOrdersRepairTick()).isEqualTo(DispatchMaintenance.TickOutcome.RAN);
        assertThat(paged.riderOrdersRepairTick()).isEqualTo(DispatchMaintenance.TickOutcome.RAN);

        InOrder order = Mockito.inOrder(riders);
        order.verify(riders).findIdsAfter(first, 2);
        order.verify(riders).findIdsAfter(b, 2);
        order.verify(riders).findIdsAfter(first, 2); // second tick: a new pass
        assertThat(metrics.snapshot().riderOrdersRepaired()).isZero();
    }

    @Test
    void aRepairTickThatCannotReachRedisIsSkippedAndAFailureIsReported() {
        when(riders.findIdsAfter(any(), anyInt())).thenReturn(List.of(UUID.randomUUID()));
        when(locations.activeOrders(anyList())).thenThrow(new RedisUnavailableException("rider_orders", true, 1,
                null));
        assertThat(maintenance.riderOrdersRepairTick())
                .isEqualTo(DispatchMaintenance.TickOutcome.SKIPPED_REDIS_UNAVAILABLE);

        // doReturn: when(...) would invoke the throwing stub while re-stubbing
        doReturn(Map.of()).when(locations).activeOrders(anyList());
        when(orders.findHeldByRiders(anyString())).thenThrow(new CannotCreateTransactionException("db down"));
        assertThat(maintenance.riderOrdersRepairTick()).isEqualTo(DispatchMaintenance.TickOutcome.FAILED);
        verify(locations, never()).repairActiveOrders(any(), any());
    }

    private static List<ILoggingEvent> captureLogs(Class<?> type, Runnable action) {
        Logger logger = (Logger) LoggerFactory.getLogger(type);
        ListAppender<ILoggingEvent> appender = new ListAppender<>();
        appender.start();
        logger.addAppender(appender);
        try {
            action.run();
        } finally {
            logger.detachAppender(appender);
        }
        return appender.list;
    }

    @SuppressWarnings({"unchecked", "rawtypes"})
    private static ArgumentCaptor<Map<String, Object>> payloadCaptor() {
        return (ArgumentCaptor) ArgumentCaptor.forClass(Map.class);
    }
}
