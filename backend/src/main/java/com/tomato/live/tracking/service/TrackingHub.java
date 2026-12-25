package com.tomato.live.tracking.service;

import com.tomato.live.common.config.AppProperties;
import com.tomato.live.orders.entity.OrderStatus;
import com.tomato.live.tracking.dto.TrackingDtos.AssignedEvent;
import com.tomato.live.tracking.dto.TrackingDtos.EtaEvent;
import com.tomato.live.tracking.dto.TrackingDtos.LocationEvent;
import com.tomato.live.tracking.dto.TrackingDtos.StatusEvent;
import com.tomato.live.tracking.dto.TrackingDtos.TrackingMessage;
import java.io.IOException;
import java.time.Duration;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executor;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.locks.ReentrantLock;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.SmartLifecycle;
import org.springframework.core.task.VirtualThreadTaskExecutor;
import org.springframework.http.MediaType;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter.SseEventBuilder;

/**
 * The open SSE streams of THIS app instance, per order (PRD §3.6). Every instance subscribes to the Redis pattern
 * {@code order:*} ({@link TrackingSubscriber}) and hands each message to {@link #onMessage}; the hub forwards it to
 * its local streams of that order, if any. So the same order can be watched through any instance.
 * <p>
 * Threads: {@link #register} runs on request threads, {@link #onMessage} on the subscriber's virtual threads,
 * {@link #heartbeat} on the scheduler, and an emitter's completion callback on a container thread. Everything here
 * is safe under all of them at once: streams join and leave through ConcurrentHashMap.compute, and the messages of
 * one order are applied one at a time under its lock. Nothing here waits for a client: events are only queued, each
 * stream has its own {@link StreamWriter}.
 * <p>
 * Shutdown: open streams would hold up the web server's graceful shutdown until its timeout, so {@link #stop} (an
 * earlier lifecycle phase) ends them; the browser's EventSource reconnects by itself.
 */
@Component
public class TrackingHub implements SmartLifecycle {

    private static final Logger log = LoggerFactory.getLogger(TrackingHub.class);

    /**
     * One tracked order on this instance: its open streams, plus what the ETA needs. {@code status} and
     * {@code riderId} start from the snapshot and are kept current by {@code status} / {@code assigned} messages.
     */
    static final class TrackedOrder {
        final UUID orderId;
        final EtaCalculator.Route route;
        final Map<SseEmitter, StreamWriter> streams = new ConcurrentHashMap<>();
        /** Held while one message is checked, applied and queued, so every stream gets the events in one order. */
        final ReentrantLock lock = new ReentrantLock();
        volatile OrderStatus status;
        volatile UUID riderId;
        /** The last ETA pushed to the streams (seconds), null before the first. */
        volatile Long lastEtaSeconds;
        /** {@code ts} of the newest location sent, null before the first. */
        volatile Long lastLocationTs;

        TrackedOrder(UUID orderId, OrderStatus status, UUID riderId, EtaCalculator.Route route) {
            this.orderId = orderId;
            this.status = status;
            this.riderId = riderId;
            this.route = route;
        }
    }

    private final ConcurrentHashMap<UUID, TrackedOrder> orders = new ConcurrentHashMap<>();
    private final EtaCalculator eta;
    private final int maxSubscribersPerOrder;
    private final Duration etaPushThreshold;
    private final Executor writers;
    private volatile boolean running;
    private volatile boolean stopping;

    @Autowired
    public TrackingHub(EtaCalculator eta, AppProperties properties) {
        this(eta, properties, new VirtualThreadTaskExecutor("tracking-writer-"));
    }

    /** {@code writers} runs the streams' writers; tests pass {@code Runnable::run} to see events synchronously. */
    TrackingHub(EtaCalculator eta, AppProperties properties, Executor writers) {
        this.writers = writers;
        this.eta = eta;
        this.maxSubscribersPerOrder = properties.tracking().maxSubscribersPerOrder();
        this.etaPushThreshold = properties.tracking().etaPushThreshold();
    }

    // ------------------------------------------------------------------ register / unregister

    /**
     * Adds {@code emitter} to the order's streams, creating the {@link TrackedOrder} for the first one. Returns false
     * (nothing added) when the order already has {@code maxSubscribersPerOrder} streams on this instance.
     * <p>
     * {@code compute} runs the lambda atomically for this key, so it cannot interleave with {@link #unregister}
     * removing the order's last stream: either this emitter joins the current TrackedOrder, or a fresh one is made.
     * An existing order keeps its own {@code status} / {@code riderId} (kept current by messages; see
     * {@link #catchUp} for the case that one was lost).
     */
    public boolean register(UUID orderId, OrderStatus status, UUID riderId, EtaCalculator.Route route,
                            SseEmitter emitter) {
        AtomicBoolean added = new AtomicBoolean();
        StreamWriter writer = new StreamWriter(emitter, writers, () -> unregister(orderId, emitter));
        orders.compute(orderId, (id, existing) -> {
            TrackedOrder order = existing != null ? existing : new TrackedOrder(id, status, riderId, route);
            if (order.streams.size() < maxSubscribersPerOrder) {
                added.set(order.streams.putIfAbsent(emitter, writer) == null);
            }
            return order; // never empty here: a new order always gets its first emitter (max >= 1)
        });
        if (!added.get()) {
            return false;
        }
        // A closed tab, a timeout or a send error all end up here; unregister is idempotent, so any overlap is fine.
        Runnable cleanup = () -> unregister(orderId, emitter);
        emitter.onCompletion(cleanup);
        emitter.onTimeout(cleanup);
        emitter.onError(e -> cleanup.run());
        if (stopping) { // checked after joining the map: stop() either saw this stream or is seen here
            writer.close();
        }
        return true;
    }

    /**
     * Removes {@code emitter}; the order leaves the map with its last stream (returning null from
     * {@code computeIfPresent} deletes the entry), atomically with {@link #register}. Safe to call repeatedly.
     */
    void unregister(UUID orderId, SseEmitter emitter) {
        orders.computeIfPresent(orderId, (id, order) -> {
            order.streams.remove(emitter);
            return order.streams.isEmpty() ? null : order;
        });
    }

    // ------------------------------------------------------------------ fan-out

    /**
     * One Pub/Sub message → SSE events on this instance's streams of that order. Every instance receives every
     * message, so "nobody watches it here" is the common case and costs one map lookup.
     */
    public void onMessage(TrackingMessage message) {
        TrackedOrder order = message.orderId() == null ? null : orders.get(message.orderId());
        if (order == null || message.type() == null) {
            return;
        }
        order.lock.lock();
        try {
            switch (message.type()) {
                case TrackingMessage.LOCATION -> onLocation(order, message);
                case TrackingMessage.ASSIGNED -> onAssigned(order, message.riderId());
                case TrackingMessage.STATUS -> onStatus(order, message);
                default -> log.debug("event=tracking_message_ignored order_id={} type={}", order.orderId,
                        message.type());
            }
        } finally {
            order.lock.unlock();
        }
    }

    /**
     * Brings a tracked order up to what Postgres says ({@code status}, {@code riderId}), sending the streams the events
     * they missed. Pub/Sub is best-effort: after a lost message the order would otherwise stay behind (wrong ETA leg)
     * for as long as anyone watches it. Does nothing when the hub is already there, or ahead.
     */
    void catchUp(UUID orderId, OrderStatus status, UUID riderId) {
        TrackedOrder order = orders.get(orderId);
        if (order == null) {
            return;
        }
        order.lock.lock();
        try {
            if (riderId != null && !riderId.equals(order.riderId)) {
                onAssigned(order, riderId);
            }
            if (progress(status) > progress(order.status)) {
                onStatus(order, TrackingMessage.status(orderId, order.status, status));
            }
        } finally {
            order.lock.unlock();
        }
    }

    // The on* methods run under order.lock.

    private void onAssigned(TrackedOrder order, UUID riderId) {
        order.riderId = riderId;
        sendToAll(order, "assigned", new AssignedEvent(order.orderId, riderId));
    }

    private void onLocation(TrackedOrder order, TrackingMessage m) {
        if (m.lat() == null || m.lng() == null) {
            return;
        }
        // Published in ts order, but each message arrives on its own thread: never move the rider backwards.
        if (m.ts() != null) {
            if (order.lastLocationTs != null && m.ts() < order.lastLocationTs) {
                return;
            }
            order.lastLocationTs = m.ts();
        }
        sendToAll(order, "location",
                new LocationEvent(order.orderId, m.riderId(), m.lat(), m.lng(), m.heading(), m.ts()));

        EtaCalculator.Eta now = eta.estimate(order.status, m.lat(), m.lng(), m.speedMps(), order.route);
        if (now == null) {
            return;
        }
        Long last = order.lastEtaSeconds;
        if (last == null || Math.abs(now.seconds() - last) >= etaPushThreshold.toSeconds()) {
            order.lastEtaSeconds = now.seconds();
            sendToAll(order, "eta", new EtaEvent(order.orderId, now.seconds(), now.phase().name()));
        }
    }

    /**
     * Messages run on one virtual thread each, so two quick status changes may arrive swapped. The state machine only
     * moves forward: a message behind the current status is late and is dropped. The SAME status is still sent, because
     * {@code TrackingService} replays it for a viewer that connected in between.
     */
    private void onStatus(TrackedOrder order, TrackingMessage m) {
        if (m.status() == null) {
            return;
        }
        if (progress(m.status()) < progress(order.status)) {
            log.debug("event=tracking_status_out_of_order order_id={} current={} late={}", order.orderId,
                    order.status, m.status());
            return;
        }
        boolean over = m.status() == OrderStatus.DELIVERED || m.status() == OrderStatus.CANCELLED;
        if (over) {
            // Remove it BEFORE sending: a viewer that joined earlier gets the event below, one registering from now on
            // gets a fresh entry (and its second read sees the final status). None is closed without the final status.
            orders.remove(order.orderId, order);
        }
        order.status = m.status();
        sendToAll(order, "status", new StatusEvent(order.orderId, m.from(), m.status()));
        if (over) {
            order.streams.values().forEach(StreamWriter::close);
        } else if (m.status() == OrderStatus.PICKED_UP) {
            order.lastEtaSeconds = null; // new leg: the next ping pushes its ETA at once
        }
    }

    /** How far along the state machine a status is; both terminal states are last. */
    private static int progress(OrderStatus status) {
        return switch (status) {
            case PLACED -> 0;
            case ACCEPTED -> 1;
            case READY -> 2;
            case PICKED_UP -> 3;
            case DELIVERED, CANCELLED -> 4;
        };
    }

    // ------------------------------------------------------------------ sending, heartbeat

    /** Queues one named event on every stream of the order. */
    private static void sendToAll(TrackedOrder order, String eventName, Object data) {
        for (StreamWriter stream : order.streams.values()) {
            stream.offer(event(eventName, data)); // a builder per stream: building it consumes it
        }
    }

    private static SseEventBuilder event(String name, Object data) {
        return SseEmitter.event().name(name).data(data, MediaType.APPLICATION_JSON);
    }

    /**
     * Sends one event directly; false when the emitter is already completed. Only for an emitter that Spring has not
     * opened yet (the snapshot): it just buffers, so it cannot block.
     */
    static boolean send(SseEmitter emitter, String eventName, Object data) {
        try {
            emitter.send(event(eventName, data));
            return true;
        } catch (IOException | IllegalStateException e) {
            return false;
        }
    }

    /** {@code : heartbeat} comment on every open stream, so proxies and load balancers keep idle streams open. */
    @Scheduled(fixedDelayString = "${app.tracking.heartbeat-interval:15s}")
    public void heartbeat() {
        for (TrackedOrder order : orders.values()) {
            for (StreamWriter stream : order.streams.values()) {
                stream.offer(SseEmitter.event().comment("heartbeat"));
            }
        }
    }

    // ------------------------------------------------------------------ lifecycle

    @Override
    public void start() {
        stopping = false;
        running = true;
    }

    /** Ends every open stream; one opened from now on ends right after its snapshot. */
    @Override
    public void stop() {
        stopping = true;
        running = false;
        int open = openStreams();
        orders.values().forEach(order -> order.streams.values().forEach(StreamWriter::close));
        log.info("event=tracking_streams_closed count={}", open);
    }

    @Override
    public boolean isRunning() {
        return running;
    }

    /** Stops in the first phase, before the web server's graceful shutdown starts waiting for open requests. */
    @Override
    public int getPhase() {
        return SmartLifecycle.DEFAULT_PHASE;
    }

    /** Orders with at least one open stream on this instance. */
    public int trackedOrders() {
        return orders.size();
    }

    /** Open streams on this instance. */
    public int openStreams() {
        return orders.values().stream().mapToInt(o -> o.streams.size()).sum();
    }
}
