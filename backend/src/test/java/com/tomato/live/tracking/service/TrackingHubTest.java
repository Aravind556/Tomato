package com.tomato.live.tracking.service;

import static org.assertj.core.api.Assertions.assertThat;

import com.tomato.live.common.config.AppProperties;
import com.tomato.live.orders.entity.OrderStatus;
import com.tomato.live.riders.service.SpeedModel;
import com.tomato.live.tracking.dto.TrackingDtos.TrackingMessage;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

/** TrackingHub: register / unregister and fan-out. Emitters are recorders: no HTTP involved. */
class TrackingHubTest {

    private static final EtaCalculator.Route ROUTE = new EtaCalculator.Route(12.97, 77.59, 12.99, 77.59);
    private static final int MAX = 3;

    private final TrackingHub hub = new TrackingHub(
            new EtaCalculator(1.3, Duration.ofMinutes(2), new SpeedModel(0.3, 2.78, 9.72, 5.56)), props(MAX), Runnable::run);

    private static AppProperties props(int maxSubscribers) {
        AppProperties p = Mockito.mock(AppProperties.class);
        Mockito.when(p.tracking()).thenReturn(new AppProperties.Tracking(Duration.ofSeconds(15),
                Duration.ofMinutes(30), 1.3, Duration.ofMinutes(2), Duration.ofSeconds(15), maxSubscribers,
                Duration.ofHours(2), Duration.ofSeconds(15), 200));
        return p;
    }

    /** Records the SSE event names sent to it, and whether it was completed. */
    static class Recorder extends SseEmitter {
        final List<String> events = new CopyOnWriteArrayList<>();
        final List<String> raw = new CopyOnWriteArrayList<>();
        volatile boolean completed;

        @Override
        public void send(SseEventBuilder builder) {
            StringBuilder text = new StringBuilder();
            builder.build().forEach(d -> text.append(d.getData()));
            raw.add(text.toString());
            for (String line : text.toString().split("\n")) {
                if (line.startsWith("event:")) {
                    events.add(line.substring("event:".length()).trim());
                }
            }
        }

        @Override
        public void complete() {
            completed = true;
        }
    }

    private static TrackingMessage location(UUID order, UUID rider, double lat) {
        return new TrackingMessage(TrackingMessage.LOCATION, order, rider, lat, 77.59, 90.0, 5.0, 1L, null, null);
    }

    // ------------------------------------------------------------------ #3 register / unregister

    @Test
    void registerTracksTheOrderAndTheLastUnregisterDropsIt() {
        UUID order = UUID.randomUUID();
        Recorder a = new Recorder();
        Recorder b = new Recorder();

        assertThat(hub.register(order, OrderStatus.READY, null, ROUTE, a)).isTrue();
        assertThat(hub.register(order, OrderStatus.READY, null, ROUTE, b)).isTrue();
        assertThat(hub.trackedOrders()).isEqualTo(1);
        assertThat(hub.openStreams()).isEqualTo(2);

        hub.unregister(order, a);
        assertThat(hub.openStreams()).isEqualTo(1);
        hub.unregister(order, b);
        hub.unregister(order, b); // completion and timeout may both fire
        assertThat(hub.trackedOrders()).isZero();
        assertThat(hub.openStreams()).isZero();
    }

    @Test
    void registerRefusesMoreThanTheLimitPerOrder() {
        UUID order = UUID.randomUUID();
        for (int i = 0; i < MAX; i++) {
            assertThat(hub.register(order, OrderStatus.READY, null, ROUTE, new Recorder())).isTrue();
        }
        assertThat(hub.register(order, OrderStatus.READY, null, ROUTE, new Recorder())).isFalse();
        assertThat(hub.openStreams()).isEqualTo(MAX);
        // another order has its own limit
        assertThat(hub.register(UUID.randomUUID(), OrderStatus.READY, null, ROUTE, new Recorder())).isTrue();
    }

    @Test
    void concurrentRegisterAndUnregisterNeverLoseAStream() throws Exception {
        TrackingHub roomy = new TrackingHub(
                new EtaCalculator(1.3, Duration.ofMinutes(2), new SpeedModel(0.3, 2.78, 9.72, 5.56)), props(1000), Runnable::run);
        UUID order = UUID.randomUUID();
        int threads = 32;
        int rounds = 500;
        CountDownLatch start = new CountDownLatch(1);
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        List<Future<?>> done = new ArrayList<>();
        List<Recorder> survivors = new CopyOnWriteArrayList<>();
        try {
            for (int t = 0; t < threads; t++) {
                done.add(pool.submit(() -> {
                    start.await();
                    for (int r = 0; r < rounds; r++) {
                        Recorder e = new Recorder();
                        roomy.register(order, OrderStatus.READY, null, ROUTE, e);
                        roomy.unregister(order, e);
                    }
                    Recorder keep = new Recorder(); // each thread leaves one stream open
                    roomy.register(order, OrderStatus.READY, null, ROUTE, keep);
                    survivors.add(keep);
                    return null;
                }));
            }
            start.countDown();
            for (Future<?> f : done) {
                f.get(30, TimeUnit.SECONDS);
            }
        } finally {
            pool.shutdownNow();
        }

        // every surviving stream is still reachable: a racing "last unregister" must not have orphaned it
        assertThat(roomy.openStreams()).isEqualTo(threads);
        roomy.onMessage(TrackingMessage.assigned(order, UUID.randomUUID()));
        assertThat(survivors).allSatisfy(r -> assertThat(r.events).containsExactly("assigned"));
    }

    // ------------------------------------------------------------------ #4 fan-out

    @Test
    void locationSendsLocationAndAFirstEta() {
        UUID order = UUID.randomUUID();
        UUID rider = UUID.randomUUID();
        Recorder e = new Recorder();
        hub.register(order, OrderStatus.PICKED_UP, rider, ROUTE, e);

        hub.onMessage(location(order, rider, 12.98));

        assertThat(e.events).containsExactly("location", "eta");
        // the recorder sees the event object itself (record toString), not the JSON MVC would write
        assertThat(e.raw.get(1)).contains("etaSeconds=").contains("phase=TO_DROPOFF");
    }

    @Test
    void etaIsPushedOnlyWhenItMovedAtLeastTheThreshold() {
        UUID order = UUID.randomUUID();
        UUID rider = UUID.randomUUID();
        Recorder e = new Recorder();
        hub.register(order, OrderStatus.PICKED_UP, rider, ROUTE, e);

        hub.onMessage(location(order, rider, 12.98));      // ≈ 1112 m × 1.3 / 5 m/s ≈ 290 s → eta
        hub.onMessage(location(order, rider, 12.98005));   // ≈ 5.5 m closer: ETA moves ~1 s → no eta
        hub.onMessage(location(order, rider, 12.985));     // ≈ 550 m closer: ETA moves ~145 s → eta

        assertThat(e.events).containsExactly("location", "eta", "location", "location", "eta");
    }

    @Test
    void statusIsForwardedAndPickupRestartsTheEta() {
        UUID order = UUID.randomUUID();
        UUID rider = UUID.randomUUID();
        Recorder e = new Recorder();
        hub.register(order, OrderStatus.READY, rider, ROUTE, e);

        hub.onMessage(location(order, rider, 12.97));
        hub.onMessage(TrackingMessage.status(order, OrderStatus.READY, OrderStatus.PICKED_UP));
        hub.onMessage(location(order, rider, 12.97)); // same spot, new leg (TO_DROPOFF): pushed again

        assertThat(e.events).containsExactly("location", "eta", "status", "location", "eta");
        assertThat(e.raw.get(4)).contains("TO_DROPOFF");
    }

    @Test
    void terminalStatusCompletesEveryStreamAndDropsTheOrder() {
        UUID order = UUID.randomUUID();
        Recorder a = new Recorder();
        Recorder b = new Recorder();
        hub.register(order, OrderStatus.PICKED_UP, UUID.randomUUID(), ROUTE, a);
        hub.register(order, OrderStatus.PICKED_UP, UUID.randomUUID(), ROUTE, b);

        hub.onMessage(TrackingMessage.status(order, OrderStatus.PICKED_UP, OrderStatus.DELIVERED));

        assertThat(a.events).containsExactly("status");
        assertThat(a.completed).isTrue();
        assertThat(b.completed).isTrue();
        assertThat(hub.trackedOrders()).isZero();
    }

    @Test
    void aLateStatusNeverMovesTheOrderBackwards() {
        UUID order = UUID.randomUUID();
        UUID rider = UUID.randomUUID();
        Recorder e = new Recorder();
        hub.register(order, OrderStatus.ACCEPTED, rider, ROUTE, e);

        // READY and PICKED_UP were published in order but delivered swapped
        hub.onMessage(TrackingMessage.status(order, OrderStatus.READY, OrderStatus.PICKED_UP));
        hub.onMessage(TrackingMessage.status(order, OrderStatus.ACCEPTED, OrderStatus.READY));
        hub.onMessage(location(order, rider, 12.98));

        assertThat(e.events).containsExactly("status", "location", "eta");
        assertThat(e.raw.getLast()).contains("TO_DROPOFF");
    }

    @Test
    void aLateLocationNeverMovesTheRiderBackwards() {
        UUID order = UUID.randomUUID();
        UUID rider = UUID.randomUUID();
        Recorder e = new Recorder();
        hub.register(order, OrderStatus.PLACED, rider, ROUTE, e);

        for (long ts : new long[] {10, 5, 20}) {
            hub.onMessage(new TrackingMessage(TrackingMessage.LOCATION, order, rider, 12.98, 77.59, null, 5.0, ts,
                    null, null));
        }

        assertThat(e.raw).hasSize(2);
        assertThat(e.raw.getFirst()).contains("ts=10");
        assertThat(e.raw.getLast()).contains("ts=20");
    }

    @Test
    void theSameStatusAgainIsStillSentForAViewerThatMissedIt() {
        UUID order = UUID.randomUUID();
        Recorder early = new Recorder();
        Recorder late = new Recorder();
        hub.register(order, OrderStatus.READY, null, ROUTE, early);
        TrackingMessage pickedUp = TrackingMessage.status(order, OrderStatus.READY, OrderStatus.PICKED_UP);
        hub.onMessage(pickedUp);

        hub.register(order, OrderStatus.READY, null, ROUTE, late); // read the order just before the change
        hub.onMessage(pickedUp); // TrackingService's replay

        assertThat(late.events).containsExactly("status");
    }

    @Test
    void assignedRemembersTheRider() {
        UUID order = UUID.randomUUID();
        UUID rider = UUID.randomUUID();
        Recorder e = new Recorder();
        hub.register(order, OrderStatus.READY, null, ROUTE, e);

        hub.onMessage(TrackingMessage.assigned(order, rider));

        assertThat(e.events).containsExactly("assigned");
        assertThat(e.raw.getFirst()).contains(rider.toString());
    }

    @Test
    void messagesForUnwatchedOrdersAndUnknownTypesAreIgnored() {
        UUID order = UUID.randomUUID();
        Recorder e = new Recorder();
        hub.register(order, OrderStatus.READY, null, ROUTE, e);

        hub.onMessage(location(UUID.randomUUID(), UUID.randomUUID(), 12.98)); // nobody watches that order here
        hub.onMessage(new TrackingMessage("surge", order, null, null, null, null, null, null, null, null));

        assertThat(e.events).isEmpty();
    }
}
