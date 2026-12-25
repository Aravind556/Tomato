package com.tomato.live.tracking.service;

import java.io.IOException;
import java.util.ArrayDeque;
import java.util.Queue;
import java.util.concurrent.Executor;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter.SseEventBuilder;

/**
 * The outgoing side of one SSE stream: a small queue and at most one task writing it. {@code SseEmitter.send} blocks
 * when the client stops reading, so {@link TrackingHub} never calls it itself: a stalled client holds up only its own
 * writer, and loses its stream once the queue is full. Events leave in the order they were offered.
 */
final class StreamWriter {

    private static final Logger log = LoggerFactory.getLogger(StreamWriter.class);

    /** Minutes of events for a healthy client; more waiting means it is not reading. */
    static final int MAX_QUEUED = 64;

    private final SseEmitter emitter;
    private final Executor executor;
    /** Called when the stream is over (ended, client gone or not reading); must be idempotent. */
    private final Runnable onDead;

    // guarded by this
    private final Queue<SseEventBuilder> queue = new ArrayDeque<>();
    private boolean writing;
    private boolean closed;

    StreamWriter(SseEmitter emitter, Executor executor, Runnable onDead) {
        this.emitter = emitter;
        this.executor = executor;
        this.onDead = onDead;
    }

    /** Queues one event and returns at once; ignored after {@link #close} or when the stream is dead. */
    void offer(SseEventBuilder event) {
        boolean overflow = false;
        synchronized (this) {
            if (closed) {
                return;
            }
            if (queue.size() >= MAX_QUEUED) {
                overflow = true;
                queue.clear();
                closed = true; // the writer completes the emitter if its blocked send ever returns
            } else {
                queue.add(event);
                if (writing) {
                    return;
                }
                writing = true;
            }
        }
        if (overflow) {
            log.info("event=tracking_stream_dropped reason=client_not_reading");
            onDead.run();
        } else {
            executor.execute(this::write);
        }
    }

    /** Ends the stream after everything already queued has been written. */
    void close() {
        synchronized (this) {
            if (closed) {
                return;
            }
            closed = true;
            if (writing) {
                return;
            }
            writing = true;
        }
        executor.execute(this::write);
    }

    private void write() {
        while (true) {
            SseEventBuilder next;
            synchronized (this) {
                next = queue.poll();
                if (next == null) {
                    writing = false;
                    if (!closed) {
                        return;
                    }
                }
            }
            if (next == null) {
                // Not left to the emitter's callbacks: Spring never registers them on an emitter completed early.
                onDead.run();
                emitter.complete();
                return;
            }
            try {
                emitter.send(next);
            } catch (IOException e) {
                die(); // the client disconnected: the container ends the request itself
                return;
            } catch (RuntimeException e) {
                die();
                if (!clientGone(e)) { // e.g. an event that cannot be serialized: nobody else would end the request
                    log.warn("event=tracking_send_failed", e);
                    emitter.completeWithError(e);
                }
                return;
            }
        }
    }

    /**
     * {@code SseEmitter.send} reports "already completed" as an IllegalStateException without a cause, and wraps every
     * unchecked failure in one: a broken pipe reported by Jackson then has an IOException among its causes.
     */
    private static boolean clientGone(RuntimeException e) {
        if (e instanceof IllegalStateException && e.getCause() == null) {
            return true;
        }
        for (Throwable cause = e.getCause(); cause != null; cause = cause.getCause()) {
            if (cause instanceof IOException) {
                return true;
            }
        }
        return false;
    }

    private void die() {
        synchronized (this) {
            closed = true;
            writing = false;
            queue.clear();
        }
        onDead.run();
    }
}
