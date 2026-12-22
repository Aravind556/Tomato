package com.tomato.live.riders.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.tomato.live.common.config.AppProperties;
import com.tomato.live.common.redis.RedisCircuitBreaker;
import com.tomato.live.common.redis.RedisUnavailableException;
import com.tomato.live.events.entity.OrderEventType;
import com.tomato.live.events.service.OrderEventLog;
import com.tomato.live.orders.repository.OrderRepository;
import com.tomato.live.riders.repository.LocationStore;
import com.tomato.live.riders.repository.LocationStore.SweptRider;
import com.tomato.live.riders.repository.RiderRepository;
import com.tomato.live.riders.service.RiderPresenceService.FlushResult;
import com.tomato.live.riders.service.RiderPresenceService.TickOutcome;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicLong;
import java.util.random.RandomGenerator;
import java.util.stream.IntStream;
import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.InOrder;
import org.slf4j.LoggerFactory;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.context.properties.source.MapConfigurationPropertySource;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.transaction.TransactionStatus;
import org.springframework.transaction.support.TransactionCallback;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Gates and batching of the presence workers (D17 / D18) with a mocked Redis store and repositories and a real
 * circuit breaker on a fake clock. Deterministic counterpart of the ITs, where a background worker of the shared
 * context may do the work first: here every statement and every Redis call is counted.
 */
class RiderPresenceServiceTest {

    private static final int BATCH = 500;
    private static final Duration WINDOW = Duration.ofSeconds(60);

    private final LocationStore store = mock(LocationStore.class);
    private final RiderRepository riders = mock(RiderRepository.class);
    private final OrderRepository orders = mock(OrderRepository.class);
    private final OrderEventLog eventLog = mock(OrderEventLog.class);
    private final TransactionTemplate tx = mock(TransactionTemplate.class);
    private final AtomicLong nanos = new AtomicLong(1_000_000_000L);
    private AppProperties properties;
    private RedisCircuitBreaker breaker;
    private RiderPresenceService presence;

    @BeforeEach
    @SuppressWarnings("unchecked")
    void setUp() {
        Map<String, String> map = new HashMap<>();
        map.put("app.jwt.secret", "a-real-jwt-secret-0123456789abcdefghijklmnop");
        map.put("app.webhook.secret", "whsec_test");
        map.put("app.admin.email", "admin@tomato.local");
        map.put("app.admin.password", "pw");
        properties = new Binder(new MapConfigurationPropertySource(map)).bind("app", AppProperties.class).get();
        assertThat(properties.riders().batchSize()).isEqualTo(BATCH);
        assertThat(properties.dispatch().riderOffline()).isEqualTo(WINDOW);

        breaker = new RedisCircuitBreaker(properties.redisBreaker(), nanos::get, RandomGenerator.of("L64X128MixRandom"));
        presence = new RiderPresenceService(store, riders, orders, eventLog, tx, breaker, properties);
        when(tx.execute(any())).thenAnswer(inv ->
                ((TransactionCallback<Object>) inv.getArgument(0)).doInTransaction(mock(TransactionStatus.class)));
        when(store.runId()).thenReturn("run-1");
        // by default every rider is still live after a commit (no ping / sweep raced the transaction)
        when(store.stillLive(anyList())).thenAnswer(inv -> inv.getArgument(0));
    }

    private void leaveStartupGrace() {
        nanos.addAndGet(WINDOW.plusSeconds(1).toNanos());
        assertThat(breaker.inRecoveryGrace(WINDOW)).isFalse();
    }

    private static List<UUID> ids(int n) {
        return IntStream.range(0, n).mapToObj(i -> UUID.randomUUID()).toList();
    }

    private static List<String> strings(List<UUID> ids) {
        return ids.stream().map(UUID::toString).toList();
    }

    /** The ids inside a {@code {id,id,...}} array literal. */
    private static List<String> arrayIds(String literal) {
        String inner = literal.substring(1, literal.length() - 1);
        return inner.isEmpty() ? List.of() : Arrays.asList(inner.split(","));
    }

    /** The ids of an array literal as UUIDs: what {@code UPDATE … RETURNING id} gives back when all flip. */
    private static List<UUID> allFlipped(String literal) {
        return arrayIds(literal).stream().map(UUID::fromString).toList();
    }

    // ------------------------------------------------------------------ came-online flush

    @Test
    void aBurstOf1200IsFlushedWithOneUpdatePerBatchOf500() {
        List<UUID> all = ids(1_200);
        when(store.popCameOnline(BATCH)).thenReturn(strings(all.subList(0, 500)), strings(all.subList(500, 1_000)),
                strings(all.subList(1_000, 1_200)));
        when(riders.markOnline(anyString())).thenAnswer(inv -> arrayIds(inv.getArgument(0)).size());

        FlushResult r = presence.flushCameOnline();

        assertThat(r).isEqualTo(new FlushResult(1_200, 1_200, 3));
        ArgumentCaptor<String> batches = ArgumentCaptor.forClass(String.class);
        verify(riders, times(3)).markOnline(batches.capture());
        List<String> flushed = new ArrayList<>();
        batches.getAllValues().forEach(b -> {
            assertThat(arrayIds(b)).hasSizeLessThanOrEqualTo(BATCH);
            flushed.addAll(arrayIds(b));
        });
        assertThat(flushed).containsExactlyInAnyOrderElementsOf(strings(all));
        verify(store, times(3)).popCameOnline(BATCH); // a short batch ends the drain: no 4th SPOP
        verify(tx, times(3)).execute(any());
        assertThat(presence.metrics().cameOnlineUpdates()).isEqualTo(3);
        assertThat(presence.metrics().cameOnlineFlushed()).isEqualTo(1_200);
    }

    @Test
    void aDbFailurePutsExactlyThatBatchBackAndTheTickReportsFailed() {
        List<UUID> batch = ids(3);
        when(store.popCameOnline(BATCH)).thenReturn(strings(batch));
        when(riders.markOnline(anyString())).thenThrow(new DataAccessResourceFailureException("db down"));

        assertThatThrownBy(presence::flushCameOnline).isInstanceOf(DataAccessResourceFailureException.class);
        ArgumentCaptor<List<String>> requeued = listCaptor();
        verify(store).requeueCameOnline(requeued.capture());
        assertThat(requeued.getValue()).containsExactlyInAnyOrderElementsOf(strings(batch));
        assertThat(presence.metrics().cameOnlineFlushFailures()).isEqualTo(1);

        assertThat(presence.flushTick()).isEqualTo(TickOutcome.FAILED);
        verify(store, times(2)).requeueCameOnline(anyList());
        assertThat(presence.metrics().cameOnlineFlushFailures()).isEqualTo(2);
    }

    @Test
    void aFailedRequeueStillSurfacesTheDbErrorNotTheRedisOne() {
        when(store.popCameOnline(BATCH)).thenReturn(strings(ids(2)));
        when(riders.markOnline(anyString())).thenThrow(new DataAccessResourceFailureException("db down"));
        org.mockito.Mockito.doThrow(new RedisUnavailableException("came_online_requeue", false, 1, null))
                .when(store).requeueCameOnline(anyList());

        assertThatThrownBy(presence::flushCameOnline).isInstanceOf(DataAccessResourceFailureException.class);
    }

    @Test
    void theFlushRunsDuringTheRecoveryGraceAndIsSkippedWhileRedisIsUnavailable() {
        assertThat(breaker.inRecoveryGrace(WINDOW)).as("process start").isTrue();
        when(store.popCameOnline(BATCH)).thenReturn(strings(ids(2)));
        assertThat(presence.flushTick()).as("came online is never gated by the grace").isEqualTo(TickOutcome.RAN);
        verify(riders).markOnline(anyString());

        when(store.popCameOnline(BATCH)).thenThrow(new RedisUnavailableException("came_online_pop", true, 3, null));
        assertThat(presence.flushTick()).isEqualTo(TickOutcome.SKIPPED_REDIS_UNAVAILABLE);
        verify(riders, times(1)).markOnline(anyString());
    }

    // ------------------------------------------------------------------ sweep gates

    @Test
    void theSweepIsSkippedDuringTheStartupGraceAndRunsAfterIt() {
        assertThat(presence.sweepTick()).isEqualTo(TickOutcome.SKIPPED_RECOVERY_GRACE);
        verify(store, never()).sweep(anyLong(), anyInt());
        verifyNoInteractions(riders, eventLog, tx);

        leaveStartupGrace();
        when(store.sweep(anyLong(), anyInt())).thenReturn(List.of());
        assertThat(presence.sweepTick()).isEqualTo(TickOutcome.RAN);
        verify(store).sweep(WINDOW.toMillis(), BATCH);
    }

    @Test
    void aRedisRestartSeenByTheSweepStartsANewGrace() {
        leaveStartupGrace();
        when(store.sweep(anyLong(), anyInt())).thenReturn(List.of());
        when(store.runId()).thenReturn("run-1", "run-2", "run-2");

        assertThat(presence.sweepTick()).as("first run_id = baseline").isEqualTo(TickOutcome.RAN);
        assertThat(presence.sweepTick()).as("run_id changed: Redis restarted").isEqualTo(TickOutcome.SKIPPED_RECOVERY_GRACE);
        nanos.addAndGet(WINDOW.minusSeconds(1).toNanos());
        assertThat(presence.sweepTick()).isEqualTo(TickOutcome.SKIPPED_RECOVERY_GRACE);
        verify(store, times(1)).sweep(anyLong(), anyInt());
    }

    @Test
    void workersSkipWithoutTouchingPostgresWhileRedisIsUnavailable() {
        leaveStartupGrace();
        when(store.runId()).thenThrow(new RedisUnavailableException("run_id", true, 2, null));

        assertThat(presence.sweepTick()).isEqualTo(TickOutcome.SKIPPED_REDIS_UNAVAILABLE);
        assertThat(presence.reconcileTick()).isEqualTo(TickOutcome.SKIPPED_REDIS_UNAVAILABLE);
        verify(store, never()).sweep(anyLong(), anyInt());
        verifyNoInteractions(riders, eventLog, tx, orders);
    }

    // ------------------------------------------------------------------ sweep body

    @Test
    void aSweepBatchLocksOrdersThenOneUpdateThenEventsInOneTransactionThenRechecksLiveness() {
        UUID r1 = UUID.randomUUID();
        UUID r2 = UUID.randomUUID();
        UUID o1 = UUID.randomUUID();
        UUID o2 = UUID.randomUUID();
        UUID gone = UUID.randomUUID();
        long seen1 = 1_766_400_000_123L;
        when(store.sweep(anyLong(), anyInt())).thenReturn(List.of(new SweptRider(r1, seen1, false),
                new SweptRider(r2, seen1 + 5, false)));
        Map<UUID, List<UUID>> active = new LinkedHashMap<>();
        active.put(r1, List.of(o1, o2, gone));
        when(store.activeOrders(anyList())).thenReturn(active);
        when(orders.lockExistingForKeyShare(anyString())).thenReturn(List.of(o1, o2));
        when(riders.markOffline(anyString())).thenReturn(List.of(r1, r2));
        when(store.stillLive(anyList())).thenReturn(List.of(r2)); // r2 pinged while the transaction ran

        RiderPresenceService.SweepResult result = presence.sweepOnce();

        assertThat(result.swept()).containsExactly(r1, r2);
        assertThat(result.markedOffline()).isEqualTo(2);
        assertThat(result.offlineEvents()).isEqualTo(2);
        verify(store).sweep(WINDOW.toMillis(), BATCH); // fewer than a batch: one round
        verify(tx, times(1)).execute(any());          // lock + UPDATE + events in ONE transaction
        ArgumentCaptor<String> offline = ArgumentCaptor.forClass(String.class);
        verify(riders, times(1)).markOffline(offline.capture());
        verify(riders, never()).markOfflineIfQuiet(anyString(), anyLong()); // the sweep is not quiet-guarded
        assertThat(arrayIds(offline.getValue())).containsExactlyInAnyOrder(r1.toString(), r2.toString());
        ArgumentCaptor<String> locked = ArgumentCaptor.forClass(String.class);
        verify(orders, times(1)).lockExistingForKeyShare(locked.capture()); // ONE lock statement for the batch
        assertThat(arrayIds(locked.getValue())).as("every candidate order id, existing or not")
                .containsExactlyInAnyOrder(o1.toString(), o2.toString(), gone.toString());

        ArgumentCaptor<Map<String, Object>> payload = mapCaptor();
        verify(eventLog).append(eq(o1), eq(OrderEventType.RIDER_WENT_OFFLINE), payload.capture(), isNull());
        verify(eventLog).append(eq(o2), eq(OrderEventType.RIDER_WENT_OFFLINE), anyMap(), isNull());
        verify(eventLog, never()).append(eq(gone), any(), anyMap(), any());
        assertThat(payload.getValue()).containsExactlyInAnyOrderEntriesOf(Map.of(
                "rider_id", r1.toString(),
                "last_seen_at", Instant.ofEpochMilli(seen1).toString(),
                "offline_after_s", 60L,
                "never_pinged", false,
                "detected_by", "SWEEPER"));

        // Redis read before the transaction; inside it the orders are locked (FOR KEY SHARE) BEFORE the riders
        // UPDATE: order -> rider lock order; events only after the UPDATE told us who flipped; the liveness
        // re-check after commit hands a rider that pinged meanwhile back to the came-online flush
        InOrder order = inOrder(store, tx, orders, riders, eventLog);
        order.verify(store).activeOrders(anyList());
        order.verify(tx).execute(any());
        order.verify(orders).lockExistingForKeyShare(anyString());
        order.verify(riders).markOffline(anyString());
        order.verify(eventLog, times(2)).append(any(), eq(OrderEventType.RIDER_WENT_OFFLINE), anyMap(), isNull());
        order.verify(store).stillLive(List.of(r1, r2));
        order.verify(store).markCameOnline(List.of(r2));
    }

    @Test
    void eventsAreWrittenOnlyForRidersThisTransactionFlipped() {
        UUID flippedHere = UUID.randomUUID();
        UUID flippedElsewhere = UUID.randomUUID(); // a concurrent sweep / reconcile / instance got there first
        UUID o1 = UUID.randomUUID();
        UUID o2 = UUID.randomUUID();
        when(store.sweep(anyLong(), anyInt())).thenReturn(List.of(new SweptRider(flippedHere, 1L, false),
                new SweptRider(flippedElsewhere, 2L, false)));
        Map<UUID, List<UUID>> active = new LinkedHashMap<>();
        active.put(flippedHere, List.of(o1));
        active.put(flippedElsewhere, List.of(o2));
        when(store.activeOrders(anyList())).thenReturn(active);
        when(orders.lockExistingForKeyShare(anyString())).thenReturn(List.of(o1, o2));
        when(riders.markOffline(anyString())).thenReturn(List.of(flippedHere));

        RiderPresenceService.SweepResult result = presence.sweepOnce();

        assertThat(result.markedOffline()).isEqualTo(1);
        assertThat(result.offlineEvents()).isEqualTo(1);
        verify(eventLog).append(eq(o1), eq(OrderEventType.RIDER_WENT_OFFLINE), anyMap(), isNull());
        verify(eventLog, never()).append(eq(o2), any(), anyMap(), any());
        assertThat(presence.metrics().riderWentOfflineEvents()).isEqualTo(1);
        assertThat(presence.metrics().sweptOffline()).isEqualTo(1);
        // both orders are still locked first (the transaction cannot know who flips before the UPDATE)
        InOrder order = inOrder(orders, riders, eventLog);
        order.verify(orders).lockExistingForKeyShare(anyString());
        order.verify(riders).markOffline(anyString());
        order.verify(eventLog).append(eq(o1), any(), anyMap(), any());
    }

    @Test
    void ridersWithoutActiveOrdersTakeNoOrderLock() {
        UUID r = UUID.randomUUID();
        when(store.sweep(anyLong(), anyInt())).thenReturn(List.of(new SweptRider(r, 1L, false)));
        when(store.activeOrders(anyList())).thenReturn(Map.of());
        when(riders.markOffline(anyString())).thenReturn(List.of(r));

        assertThat(presence.sweepOnce().markedOffline()).isEqualTo(1);
        verifyNoInteractions(orders, eventLog);
    }

    /**
     * D19: a swept eval rider that never pinged reports its seed time (never the shifted deadline score),
     * {@code never_pinged: true} and the never-pinged window it was given; a pinged rider in the same batch keeps
     * the normal payload. The sweep result lists the never-pinged ones.
     */
    @Test
    void aNeverPingedRiderIsReportedWithItsSeedTimeAndTheNeverPingedWindow() {
        UUID seeded = UUID.randomUUID();
        UUID pinged = UUID.randomUUID();
        UUID o1 = UUID.randomUUID();
        UUID o2 = UUID.randomUUID();
        long seededAt = 1_766_400_000_000L;
        long pingedAt = 1_766_400_100_000L;
        when(store.sweep(anyLong(), anyInt())).thenReturn(List.of(new SweptRider(seeded, seededAt, true),
                new SweptRider(pinged, pingedAt, false)));
        Map<UUID, List<UUID>> active = new LinkedHashMap<>();
        active.put(seeded, List.of(o1));
        active.put(pinged, List.of(o2));
        when(store.activeOrders(anyList())).thenReturn(active);
        when(orders.lockExistingForKeyShare(anyString())).thenReturn(List.of(o1, o2));
        when(riders.markOffline(anyString())).thenReturn(List.of(seeded, pinged));

        RiderPresenceService.SweepResult result = presence.sweepOnce();

        assertThat(result.swept()).containsExactly(seeded, pinged);
        assertThat(result.neverPinged()).containsExactly(seeded);
        ArgumentCaptor<Map<String, Object>> first = mapCaptor();
        verify(eventLog).append(eq(o1), eq(OrderEventType.RIDER_WENT_OFFLINE), first.capture(), isNull());
        assertThat(first.getValue()).containsExactlyInAnyOrderEntriesOf(Map.of(
                "rider_id", seeded.toString(),
                "last_seen_at", Instant.ofEpochMilli(seededAt).toString(),
                "offline_after_s", properties.riders().neverPingedOfflineAfter().toSeconds(),
                "never_pinged", true,
                "detected_by", "SWEEPER"));
        assertThat(properties.riders().neverPingedOfflineAfter()).as("default").isEqualTo(Duration.ofMinutes(10));
        ArgumentCaptor<Map<String, Object>> second = mapCaptor();
        verify(eventLog).append(eq(o2), eq(OrderEventType.RIDER_WENT_OFFLINE), second.capture(), isNull());
        assertThat(second.getValue()).containsExactlyInAnyOrderEntriesOf(Map.of(
                "rider_id", pinged.toString(),
                "last_seen_at", Instant.ofEpochMilli(pingedAt).toString(),
                "offline_after_s", 60L,
                "never_pinged", false,
                "detected_by", "SWEEPER"));
    }

    // ------------------------------------------------------------------ flush re-check (swept after SPOP)

    @Test
    void aFlushedRiderSweptBeforeTheFlushCommittedIsMarkedOfflineAgainAfterCommit() {
        UUID live = UUID.randomUUID();
        UUID swept = UUID.randomUUID(); // SPOPped, then sweep.lua took it out of riders:last_seen
        UUID order = UUID.randomUUID();
        when(store.popCameOnline(BATCH)).thenReturn(strings(List.of(live, swept)));
        when(riders.markOnline(anyString())).thenReturn(2);
        when(store.stillLive(List.of(live, swept))).thenReturn(List.of(live));
        when(store.stillLive(List.of(swept))).thenReturn(List.of());
        when(store.activeOrders(List.of(swept))).thenReturn(Map.of(swept, List.of(order)));
        when(orders.lockExistingForKeyShare(anyString())).thenReturn(List.of(order));
        when(riders.markOffline(anyString())).thenReturn(List.of(swept));

        FlushResult r = presence.flushCameOnline();

        assertThat(r).isEqualTo(new FlushResult(2, 2, 1));
        verify(riders).markOffline("{" + swept + "}"); // only the swept one, unguarded (it just came online)
        verify(riders, never()).markOfflineIfQuiet(anyString(), anyLong());
        ArgumentCaptor<Map<String, Object>> payload = mapCaptor();
        verify(eventLog).append(eq(order), eq(OrderEventType.RIDER_WENT_OFFLINE), payload.capture(), isNull());
        Map<String, Object> expected = new HashMap<>();
        expected.put("rider_id", swept.toString());
        expected.put("last_seen_at", null);
        expected.put("offline_after_s", 60L);
        expected.put("never_pinged", null); // unknown: the rider is already gone from Redis
        expected.put("detected_by", "RECONCILE");
        assertThat(payload.getValue()).containsExactlyInAnyOrderEntriesOf(expected);
        // the re-check runs AFTER the online UPDATE committed (own transaction), never inside it
        InOrder inOrder = inOrder(tx, riders, store);
        inOrder.verify(tx).execute(any());
        inOrder.verify(riders).markOnline(anyString());
        inOrder.verify(store).stillLive(List.of(live, swept));
        inOrder.verify(tx).execute(any());
        inOrder.verify(riders).markOffline(anyString());
        verify(tx, times(2)).execute(any());
    }

    @Test
    void aFlushWhoseRidersAreAllStillLiveTouchesNothingElse() {
        when(store.popCameOnline(BATCH)).thenReturn(strings(ids(3)));
        when(riders.markOnline(anyString())).thenReturn(3);

        presence.flushCameOnline();

        verify(riders, never()).markOffline(anyString());
        verify(tx, times(1)).execute(any());
        verifyNoInteractions(eventLog, orders);
    }

    @Test
    void aFailedLivenessRecheckAfterTheFlushIsLoggedNotThrown() {
        when(store.popCameOnline(BATCH)).thenReturn(strings(ids(2)));
        when(riders.markOnline(anyString())).thenReturn(2);
        when(store.stillLive(anyList())).thenThrow(new RedisUnavailableException("still_live", false, 1, null));

        assertThat(presence.flushTick()).as("committed already; reconcile repairs").isEqualTo(TickOutcome.RAN);
        verify(riders, never()).markOffline(anyString());
    }

    // ------------------------------------------------------------------ reconcile

    @Test
    void reconcileDuringTheGraceOnlyRunsTheCameOnlineDirection() {
        UUID liveOnlyInRedis = UUID.randomUUID();
        UUID onlineOnlyInPg = UUID.randomUUID();
        when(riders.findOnlineIds()).thenReturn(List.of(onlineOnlyInPg));
        when(store.liveRiderIds()).thenReturn(Set.of(liveOnlyInRedis));

        assertThat(presence.reconcileTick()).isEqualTo(TickOutcome.RAN_ONLINE_DIRECTION_ONLY);

        verify(riders).markOnline("{" + liveOnlyInRedis + "}");
        verify(riders, never()).markOffline(anyString());
        verify(riders, never()).markOfflineIfQuiet(anyString(), anyLong());
        verifyNoInteractions(eventLog);
    }

    @Test
    void reconcileOutsideTheGraceFixesBothDirectionsInBatches() {
        leaveStartupGrace();
        List<UUID> pgOnly = ids(1_200);
        List<UUID> redisOnly = ids(501);
        UUID both = UUID.randomUUID();
        List<UUID> pg = new ArrayList<>(pgOnly);
        pg.add(both);
        Set<UUID> live = new HashSet<>(redisOnly);
        live.add(both);
        when(riders.findOnlineIds()).thenReturn(pg);
        when(store.liveRiderIds()).thenReturn(live);
        when(riders.markOnline(anyString())).thenAnswer(inv -> arrayIds(inv.getArgument(0)).size());
        when(riders.markOfflineIfQuiet(anyString(), anyLong())).thenAnswer(inv -> allFlipped(inv.getArgument(0)));

        assertThat(presence.reconcileTick()).isEqualTo(TickOutcome.RAN);

        ArgumentCaptor<String> on = ArgumentCaptor.forClass(String.class);
        verify(riders, times(2)).markOnline(on.capture()); // 501 = 500 + 1
        ArgumentCaptor<String> off = ArgumentCaptor.forClass(String.class);
        // 1200 = 500 + 500 + 200, each skipping riders that came online within the last offline window
        verify(riders, times(3)).markOfflineIfQuiet(off.capture(), eq(WINDOW.toMillis()));
        verify(riders, never()).markOffline(anyString());
        List<String> onIds = on.getAllValues().stream().flatMap(b -> arrayIds(b).stream()).toList();
        List<String> offIds = off.getAllValues().stream().flatMap(b -> arrayIds(b).stream()).toList();
        assertThat(onIds).containsExactlyInAnyOrderElementsOf(strings(redisOnly));
        assertThat(offIds).containsExactlyInAnyOrderElementsOf(strings(pgOnly));
        assertThat(presence.metrics().reconcileFixes()).isEqualTo(1_701);
    }

    // ------------------------------------------------------------------ rounds per tick (config)

    @Test
    void theNumberOfRoundsPerTickComesFromConfig() {
        Map<String, String> map = new HashMap<>();
        map.put("app.jwt.secret", "a-real-jwt-secret-0123456789abcdefghijklmnop");
        map.put("app.webhook.secret", "whsec_test");
        map.put("app.admin.email", "admin@tomato.local");
        map.put("app.admin.password", "pw");
        map.put("app.riders.max-rounds-per-tick", "2");
        AppProperties two = new Binder(new MapConfigurationPropertySource(map)).bind("app", AppProperties.class).get();
        RiderPresenceService limited = new RiderPresenceService(store, riders, orders, eventLog, tx, breaker, two);
        // an endless backlog: every SPOP / sweep round comes back full
        when(store.popCameOnline(BATCH)).thenAnswer(inv -> strings(ids(BATCH)));
        when(riders.markOnline(anyString())).thenAnswer(inv -> arrayIds(inv.getArgument(0)).size());
        when(store.sweep(anyLong(), eq(BATCH))).thenAnswer(inv -> ids(BATCH).stream()
                .map(id -> new SweptRider(id, 1L, false)).toList());
        when(riders.markOffline(anyString())).thenReturn(List.of());

        assertThat(limited.flushCameOnline().popped()).isEqualTo(2 * BATCH);
        verify(store, times(2)).popCameOnline(BATCH);
        assertThat(limited.sweepOnce().swept()).hasSize(2 * BATCH);
        verify(store, times(2)).sweep(anyLong(), eq(BATCH));
        assertThat(AppProperties.Riders.DEFAULTS.maxRoundsPerTick()).as("default").isEqualTo(20);
    }

    // ------------------------------------------------------------------ log flood during an outage

    /**
     * Review fix: during a DB outage every tick failed with a full stack trace (the flush once per second). Now
     * the first failure of a streak has the stack, later ones are one WARN line with the count, and the first
     * successful run logs one INFO line.
     */
    @Test
    void aFailureStreakLogsTheStackOnlyOnceThenCountsAndLogsTheRecovery() {
        when(store.popCameOnline(BATCH)).thenReturn(strings(ids(2)), strings(ids(2)), strings(ids(2)), List.of());
        when(riders.markOnline(anyString())).thenThrow(new DataAccessResourceFailureException("db down"));

        List<ILoggingEvent> logged = captureLogs(() -> {
            for (int i = 0; i < 3; i++) {
                assertThat(presence.flushTick()).isEqualTo(TickOutcome.FAILED);
            }
            assertThat(presence.flushTick()).as("DB back, queue empty").isEqualTo(TickOutcome.RAN);
            assertThat(presence.flushTick()).isEqualTo(TickOutcome.RAN);
        });

        List<ILoggingEvent> failures = events(logged, "event=came_online_flush_failed");
        assertThat(failures).hasSize(3);
        assertThat(failures.get(0).getLevel()).isEqualTo(Level.ERROR);
        assertThat(failures.get(0).getThrowableProxy()).as("stack on the first failure").isNotNull();
        assertThat(failures.get(0).getFormattedMessage()).contains("consecutive_failures=1");
        for (int i = 1; i < 3; i++) {
            assertThat(failures.get(i).getLevel()).isEqualTo(Level.WARN);
            assertThat(failures.get(i).getThrowableProxy()).as("no stack on failure %d", i + 1).isNull();
            assertThat(failures.get(i).getFormattedMessage()).contains("consecutive_failures=" + (i + 1))
                    .contains("DataAccessResourceFailureException");
        }
        List<ILoggingEvent> recovered = events(logged, "event=came_online_flush_recovered");
        assertThat(recovered).as("one INFO line on recovery, none for the next clean run").hasSize(1);
        assertThat(recovered.get(0).getLevel()).isEqualTo(Level.INFO);
        assertThat(recovered.get(0).getFormattedMessage()).contains("after_failures=3");
    }

    @Test
    void sweepAndReconcileTicksThrottleTheirFailureLogsTheSameWay() {
        leaveStartupGrace();
        when(store.sweep(anyLong(), anyInt())).thenThrow(new IllegalStateException("db down"))
                .thenThrow(new IllegalStateException("db down")).thenReturn(List.of());
        when(riders.findOnlineIds()).thenThrow(new DataAccessResourceFailureException("db down"))
                .thenThrow(new DataAccessResourceFailureException("db down")).thenReturn(List.of());

        List<ILoggingEvent> logged = captureLogs(() -> {
            for (int i = 0; i < 2; i++) {
                assertThat(presence.sweepTick()).isEqualTo(TickOutcome.FAILED);
                assertThat(presence.reconcileTick()).isEqualTo(TickOutcome.FAILED);
            }
            assertThat(presence.sweepTick()).isEqualTo(TickOutcome.RAN);
            assertThat(presence.reconcileTick()).isEqualTo(TickOutcome.RAN);
        });

        for (String task : List.of("offline_sweep", "presence_reconcile")) {
            List<ILoggingEvent> failures = events(logged, "event=" + task + "_failed");
            assertThat(failures).as(task).hasSize(2);
            assertThat(failures.get(0).getThrowableProxy()).as(task + " first").isNotNull();
            assertThat(failures.get(1).getLevel()).isEqualTo(Level.WARN);
            assertThat(failures.get(1).getThrowableProxy()).as(task + " second").isNull();
            assertThat(failures.get(1).getFormattedMessage()).contains("consecutive_failures=2");
            assertThat(events(logged, "event=" + task + "_recovered")).as(task).singleElement()
                    .satisfies(e -> assertThat(e.getFormattedMessage()).contains("after_failures=2"));
        }
    }

    private static List<ILoggingEvent> captureLogs(Runnable work) {
        Logger logger = (Logger) LoggerFactory.getLogger(RiderPresenceService.class);
        ListAppender<ILoggingEvent> appender = new ListAppender<>();
        appender.start();
        logger.addAppender(appender);
        try {
            work.run();
        } finally {
            logger.detachAppender(appender);
        }
        return new ArrayList<>(appender.list);
    }

    private static List<ILoggingEvent> events(List<ILoggingEvent> all, String prefix) {
        return all.stream().filter(e -> e.getFormattedMessage().startsWith(prefix + " ")).toList();
    }

    @SuppressWarnings({"unchecked", "rawtypes"})
    private static ArgumentCaptor<List<String>> listCaptor() {
        return (ArgumentCaptor) ArgumentCaptor.forClass(List.class);
    }

    @SuppressWarnings({"unchecked", "rawtypes"})
    private static ArgumentCaptor<Map<String, Object>> mapCaptor() {
        return (ArgumentCaptor) ArgumentCaptor.forClass(Map.class);
    }
}
