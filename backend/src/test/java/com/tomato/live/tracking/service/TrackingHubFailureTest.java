package com.tomato.live.tracking.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.awaitility.Awaitility.await;

import com.tomato.live.common.config.AppProperties;
import com.tomato.live.orders.entity.OrderStatus;
import com.tomato.live.riders.service.SpeedModel;
import com.tomato.live.tracking.dto.TrackingDtos.TrackingMessage;
import com.tomato.live.tracking.service.TrackingHubTest.Recorder;
import java.io.IOException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.Mockito;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

/** TrackingHub: broken streams, heartbeat, stream end, ETA threshold boundary, junk messages. No HTTP involved. */
class TrackingHubFailureTest {

    private static final EtaCalculator.Route ROUTE = new EtaCalculator.Route(12.97, 77.59, 12.99, 77.59);
    private static final double SPEED = 5.0;

    private final EtaCalculator eta =
            new EtaCalculator(1.3, Duration.ofMinutes(2), new SpeedModel(0.3, 2.78, 9.72, 5.56));
    private final TrackingHub hub = new TrackingHub(eta, props(), Runnable::run);
    private final UUID order = UUID.randomUUID();
    private final UUID rider = UUID.randomUUID();

    private static AppProperties props() {
        AppProperties p = Mockito.mock(AppProperties.class);
        Mockito.when(p.tracking()).thenReturn(new AppProperties.Tracking(Duration.ofSeconds(15),
                Duration.ofMinutes(30), 1.3, Duration.ofMinutes(2), Duration.ofSeconds(15), 1000,
                Duration.ofHours(2), Duration.ofSeconds(15), 200));
        return p;
    }

    /** A stream whose client is gone: every send fails the way SseEmitter reports it. */
    private static final class Broken extends SseEmitter {
        private final boolean io;
        int attempts;

        Broken(boolean io) {
            this.io = io;
        }

        @Override
        public void send(SseEventBuilder builder) throws IOException {
            attempts++;
            if (io) {
                throw new IOException("Broken pipe");
            }
            throw new IllegalStateException("ResponseBodyEmitter has already completed");
        }
    }

    private void register(SseEmitter emitter, OrderStatus status) {
        assertThat(hub.register(order, status, rider, ROUTE, emitter)).isTrue();
    }

    private TrackingMessage location(Double lat) {
        return new TrackingMessage(TrackingMessage.LOCATION, order, rider, lat, 77.59, null, SPEED, 1L, null, null);
    }

    // ------------------------------------------------------------------ a broken stream

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void aStreamThatFailsIsDroppedAndTheOthersStillGetTheEvent(boolean ioException) {
        Broken broken = new Broken(ioException);
        List<Recorder> healthy = List.of(new Recorder(), new Recorder(), new Recorder());
        register(healthy.get(0), OrderStatus.PICKED_UP);
        register(broken, OrderStatus.PICKED_UP);
        register(healthy.get(1), OrderStatus.PICKED_UP);
        register(healthy.get(2), OrderStatus.PICKED_UP);

        hub.onMessage(location(12.98));

        assertThat(broken.attempts).as("not tried again for the eta event").isEqualTo(1);
        assertThat(hub.openStreams()).isEqualTo(3);
        assertThat(healthy).allSatisfy(r -> assertThat(r.events).containsExactly("location", "eta"));
    }

    @Test
    void theOrderIsDroppedWhenItsOnlyStreamFails() {
        register(new Broken(true), OrderStatus.READY);

        hub.onMessage(TrackingMessage.assigned(order, rider));

        assertThat(hub.trackedOrders()).isZero();
    }

    // ------------------------------------------------------------------ heartbeat

    @Test
    void heartbeatIsACommentOnEveryStreamOfEveryOrder() {
        Recorder a = new Recorder();
        Recorder b = new Recorder();
        Recorder otherOrder = new Recorder();
        register(a, OrderStatus.READY);
        register(b, OrderStatus.READY);
        hub.register(UUID.randomUUID(), OrderStatus.PLACED, null, ROUTE, otherOrder);

        hub.heartbeat();

        assertThat(List.of(a, b, otherOrder)).allSatisfy(r -> {
            assertThat(r.events).as("a comment is not an event").isEmpty();
            assertThat(r.raw).singleElement().asString().startsWith(":").contains("heartbeat").endsWith("\n\n");
        });
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void heartbeatDropsADeadStreamAndReachesTheOthers(boolean ioException) {
        Recorder alive = new Recorder();
        Recorder otherOrder = new Recorder();
        register(new Broken(ioException), OrderStatus.READY);
        register(alive, OrderStatus.READY);
        hub.register(UUID.randomUUID(), OrderStatus.READY, null, ROUTE, new Broken(ioException));
        hub.register(UUID.randomUUID(), OrderStatus.READY, null, ROUTE, otherOrder);

        hub.heartbeat();

        assertThat(alive.raw).hasSize(1);
        assertThat(otherOrder.raw).hasSize(1);
        assertThat(hub.openStreams()).isEqualTo(2);
        assertThat(hub.trackedOrders()).isEqualTo(2);
    }

    @Test
    void heartbeatWithoutStreamsDoesNothing() {
        assertThatCode(hub::heartbeat).doesNotThrowAnyException();
    }

    // ------------------------------------------------------------------ end of the stream

    @ParameterizedTest
    @EnumSource(value = OrderStatus.class, names = {"DELIVERED", "CANCELLED"})
    void aTerminalStatusIsSentThenEndsEveryStreamAndLaterMessagesAreIgnored(OrderStatus terminal) {
        Recorder a = new Recorder();
        Recorder b = new Recorder();
        register(a, OrderStatus.READY);
        register(b, OrderStatus.READY);

        hub.onMessage(TrackingMessage.status(order, OrderStatus.READY, terminal));
        hub.onMessage(location(12.98));

        assertThat(List.of(a, b)).allSatisfy(r -> {
            assertThat(r.events).containsExactly("status");
            assertThat(r.completed).isTrue();
        });
        assertThat(hub.trackedOrders()).isZero();
    }

    @ParameterizedTest
    @EnumSource(value = OrderStatus.class, names = {"PLACED", "ACCEPTED", "READY", "PICKED_UP"})
    void aNonTerminalStatusKeepsTheStreamOpen(OrderStatus status) {
        Recorder e = new Recorder();
        register(e, OrderStatus.PLACED);

        hub.onMessage(TrackingMessage.status(order, OrderStatus.PLACED, status));

        assertThat(e.completed).isFalse();
        assertThat(hub.openStreams()).isEqualTo(1);
    }

    /**
     * A viewer that registers while the order's streams are being ended must not be forgotten: it is either ended
     * too, or still in the hub (where {@code TrackingService}'s replay of the missed status then ends it). Otherwise
     * its connection hangs without events or heartbeats until the emitter timeout (30 min).
     */
    @Test
    void aViewerRegisteringWhileTheStreamsAreEndedIsNotOrphaned() {
        List<Recorder> late = new CopyOnWriteArrayList<>();
        for (int i = 0; i < 20; i++) {
            register(new Recorder() {
                @Override
                public void complete() {
                    super.complete();
                    if (late.size() < 200) { // other viewers arrive exactly now
                        for (int j = 0; j < 10; j++) {
                            Recorder viewer = new Recorder();
                            register(viewer, OrderStatus.PICKED_UP);
                            late.add(viewer);
                        }
                    }
                }
            }, OrderStatus.PICKED_UP);
        }

        TrackingMessage delivered = TrackingMessage.status(order, OrderStatus.PICKED_UP, OrderStatus.DELIVERED);
        hub.onMessage(delivered);
        hub.onMessage(delivered); // what the late viewers' replayMissedChanges does

        assertThat(late).hasSize(200);
        assertThat(late.stream().filter(r -> !r.completed).count())
                .as("late viewers neither ended nor reachable").isZero();
        assertThat(hub.trackedOrders()).isZero();
    }

    /** Viewers that register while the final status is being sent must still see it before their stream ends. */
    @Test
    void aViewerRegisteringWhileTheFinalStatusIsSentStillSeesIt() {
        List<Recorder> late = new ArrayList<>();
        register(new Recorder() {
            @Override
            public void send(SseEventBuilder builder) {
                super.send(builder);
                for (int i = 0; i < 50; i++) {
                    Recorder viewer = new Recorder();
                    register(viewer, OrderStatus.PICKED_UP);
                    late.add(viewer);
                }
            }
        }, OrderStatus.PICKED_UP);

        TrackingMessage delivered = TrackingMessage.status(order, OrderStatus.PICKED_UP, OrderStatus.DELIVERED);
        hub.onMessage(delivered);
        hub.onMessage(delivered); // what the late viewers' replayMissedChanges does

        assertThat(late).hasSize(50).allSatisfy(r -> {
            assertThat(r.events).containsExactly("status");
            assertThat(r.completed).isTrue();
        });
    }

    // ------------------------------------------------------------------ eta

    /** PRD §3.6: pushed when it changed by 15 s OR MORE, compared with the last PUSHED value (no silent drift). */
    @Test
    void etaIsPushedAtExactlyTheThresholdAndDriftAccumulates() {
        Recorder e = new Recorder();
        register(e, OrderStatus.PICKED_UP);
        double start = 12.975;
        hub.onMessage(location(start));
        assertThat(e.events).containsExactly("location", "eta");

        hub.onMessage(location(latWhereEtaDroppedBy(start, 8)));
        hub.onMessage(location(latWhereEtaDroppedBy(start, 14)));
        assertThat(e.events).as("8 s, then 14 s below the pushed value: no push")
                .containsExactly("location", "eta", "location", "location");

        hub.onMessage(location(latWhereEtaDroppedBy(start, 15)));
        assertThat(e.events).containsExactly("location", "eta", "location", "location", "location", "eta");
    }

    private double latWhereEtaDroppedBy(double start, long seconds) {
        long from = etaAt(start);
        for (double lat = start; lat < 12.99; lat += 0.000005) { // ≈ 0.56 m ≈ 0.15 s of riding
            if (from - etaAt(lat) == seconds) {
                return lat;
            }
        }
        throw new AssertionError("no latitude with an ETA " + seconds + " s lower");
    }

    private long etaAt(double lat) {
        return eta.estimate(OrderStatus.PICKED_UP, lat, 77.59, SPEED, ROUTE).seconds();
    }

    @ParameterizedTest
    @EnumSource(value = OrderStatus.class, names = {"PLACED", "ACCEPTED"})
    void aLocationWithoutAnEtaIsStillForwarded(OrderStatus status) {
        Recorder e = new Recorder();
        register(e, status);

        hub.onMessage(location(12.98));

        assertThat(e.events).containsExactly("location");
    }

    // ------------------------------------------------------------------ a client that stops reading

    /** Its send blocks until released, like a write to a full socket buffer. */
    private static final class Stalled extends Recorder {
        private final CountDownLatch sending = new CountDownLatch(1);
        private final CountDownLatch release = new CountDownLatch(1);

        @Override
        public void send(SseEventBuilder builder) {
            sending.countDown();
            try {
                release.await();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            super.send(builder);
        }
    }

    @Test
    void aStalledClientHoldsUpNobodyElseAndIsDroppedWhenItsQueueIsFull() throws Exception {
        TrackingHub live = new TrackingHub(eta, props()); // real writers: one virtual thread per stream
        Stalled stalled = new Stalled();
        Recorder healthy = new Recorder();
        live.register(order, OrderStatus.READY, rider, ROUTE, stalled);
        live.register(order, OrderStatus.READY, rider, ROUTE, healthy);
        try {
            live.heartbeat();
            assertThat(stalled.sending.await(5, TimeUnit.SECONDS)).isTrue();
            for (int i = 1; i <= StreamWriter.MAX_QUEUED + 1; i++) {
                live.heartbeat();
                int sent = i + 1;
                await().pollInterval(Duration.ofMillis(2)).atMost(Duration.ofSeconds(5))
                        .until(() -> healthy.raw.size() == sent);
            }

            assertThat(live.openStreams()).as("only the healthy stream is left").isEqualTo(1);
        } finally {
            stalled.release.countDown();
        }
        await().atMost(Duration.ofSeconds(5)).until(() -> stalled.completed);
        assertThat(healthy.completed).isFalse();
    }

    // ------------------------------------------------------------------ shutdown

    @Test
    void stopEndsEveryStreamAndOneOpenedAfterwards() {
        Recorder open = new Recorder();
        register(open, OrderStatus.READY);

        hub.stop();
        Recorder late = new Recorder();
        register(late, OrderStatus.READY);

        assertThat(open.completed).isTrue();
        assertThat(late.completed).isTrue();
        assertThat(hub.openStreams()).as("no slot stays taken").isZero();

        hub.start();
        Recorder afterRestart = new Recorder();
        register(afterRestart, OrderStatus.READY);
        assertThat(afterRestart.completed).isFalse();
    }

    // ------------------------------------------------------------------ junk

    @Test
    void incompleteMessagesAreIgnored() {
        Recorder e = new Recorder();
        register(e, OrderStatus.READY);
        List<TrackingMessage> junk = new ArrayList<>();
        junk.add(location(null));
        junk.add(new TrackingMessage(null, order, rider, 12.98, 77.59, null, null, 1L, null, null));
        junk.add(new TrackingMessage(TrackingMessage.LOCATION, null, rider, 12.98, 77.59, null, null, 1L, null, null));

        assertThatCode(() -> junk.forEach(hub::onMessage)).doesNotThrowAnyException();

        assertThat(e.events).isEmpty();
        assertThat(hub.openStreams()).isEqualTo(1);
    }
}
