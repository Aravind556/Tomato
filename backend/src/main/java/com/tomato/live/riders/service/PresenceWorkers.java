package com.tomato.live.riders.service;

import com.tomato.live.common.config.AppProperties;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnBooleanProperty;
import org.springframework.context.SmartLifecycle;
import org.springframework.scheduling.annotation.SchedulingConfigurer;
import org.springframework.scheduling.config.FixedDelayTask;
import org.springframework.scheduling.config.ScheduledTaskRegistrar;
import org.springframework.stereotype.Component;

/**
 * Schedules the presence workers of {@link RiderPresenceService} with the intervals from {@code app.riders.*}.
 * Not created when {@code app.workers.enabled=false}. The gates (breaker OPEN, recovery grace) live in the
 * {@code *Tick} methods.
 * <p>
 * With virtual threads, Spring's {@code SimpleAsyncTaskScheduler} runs every fixed-delay task on ONE shared
 * scheduler thread, so a slow reconcile (e.g. waiting for a pooled connection) would hold up the 1 s
 * came-online flush. Each tick therefore only hands its work to a fresh virtual thread, and a task whose
 * previous run is still going is skipped (never two runs of the same task at once in this process).
 * <p>
 * Shutdown ({@link SmartLifecycle#stop}, in the first lifecycle phase, so before the web server, the Redis
 * connection factory or the connection pool are stopped): no new tick starts, and in-flight ticks get up to
 * {@code app.riders.worker-shutdown-timeout} (default 5 s) to finish; any still running then is logged.
 */
@Component
@ConditionalOnBooleanProperty(name = "app.workers.enabled", matchIfMissing = true)
public class PresenceWorkers implements SchedulingConfigurer, SmartLifecycle {

    private static final Logger log = LoggerFactory.getLogger(PresenceWorkers.class);

    private final RiderPresenceService presence;
    private final AppProperties.Riders config;
    private final Ticks ticks = new Ticks();
    private volatile boolean running;

    public PresenceWorkers(RiderPresenceService presence, AppProperties properties) {
        this.presence = presence;
        this.config = properties.riders();
    }

    @Override
    public void configureTasks(ScheduledTaskRegistrar registrar) {
        registrar.addFixedDelayTask(new FixedDelayTask(ticks.nonOverlapping("came-online-flush", presence::flushTick),
                config.cameOnlineFlushInterval(), config.cameOnlineFlushInterval()));
        registrar.addFixedDelayTask(new FixedDelayTask(ticks.nonOverlapping("offline-sweep", presence::sweepTick),
                config.sweepInterval(), config.sweepInterval()));
        registrar.addFixedDelayTask(new FixedDelayTask(
                ticks.nonOverlapping("presence-reconcile", presence::reconcileTick),
                config.reconcileInterval(), config.reconcileInterval()));
    }

    // ------------------------------------------------------------------ lifecycle

    @Override
    public void start() {
        ticks.resume();
        running = true;
    }

    @Override
    public void stop() {
        running = false;
        Duration bound = config.workerShutdownTimeout();
        List<String> stillRunning = ticks.stopAndAwait(bound);
        if (stillRunning.isEmpty()) {
            log.info("event=presence_workers_stopped in_flight_left=0");
        } else {
            log.warn("event=presence_workers_stop_timeout waited_ms={} still_running={}", bound.toMillis(),
                    stillRunning);
        }
    }

    @Override
    public boolean isRunning() {
        return running;
    }

    /** Stop first (highest phase): before the web server's graceful shutdown and Redis / DB resources. */
    @Override
    public int getPhase() {
        return SmartLifecycle.DEFAULT_PHASE;
    }

    /** Kept for the existing tests: a standalone gate (no shutdown tracking shared with the beans). */
    static Runnable nonOverlapping(String name, Runnable task) {
        return new Ticks().nonOverlapping(name, task);
    }

    // ------------------------------------------------------------------ tick gate

    /**
     * Runs each tick on its own virtual thread, skips a tick whose previous run is still active, and tracks the
     * in-flight threads so shutdown can stop new ticks and wait for the running ones.
     */
    static final class Ticks {

        private final Map<Thread, String> inFlight = new ConcurrentHashMap<>();
        private boolean stopping; // guarded by this

        Runnable nonOverlapping(String name, Runnable task) {
            AtomicBoolean busy = new AtomicBoolean();
            return () -> {
                if (!busy.compareAndSet(false, true)) {
                    log.debug("event=presence_tick_skipped task={} reason=previous_run_active", name);
                    return;
                }
                Thread worker = null;
                try {
                    worker = Thread.ofVirtual().name("presence-" + name).unstarted(() -> {
                        try {
                            task.run();
                        } catch (RuntimeException e) {
                            // Ticks log their own failures (once per streak), so reaching this is a bug in a tick's own
                            // error handling: log it with the stack, keep it off the default uncaught-exception
                            // handler, and let the next tick run as normal.
                            log.error("event=presence_tick_failed task={}", name, e);
                        } finally {
                            inFlight.remove(Thread.currentThread());
                            busy.set(false);
                        }
                    });
                    synchronized (this) { // checked together with stopAndAwait's flag: no tick slips past it
                        if (stopping) {
                            busy.set(false);
                            log.debug("event=presence_tick_skipped task={} reason=shutting_down", name);
                            return;
                        }
                        inFlight.put(worker, name);
                        worker.start();
                    }
                } catch (RuntimeException | Error e) {
                    if (worker != null) {
                        inFlight.remove(worker);
                    }
                    busy.set(false);
                    throw e;
                }
            };
        }

        synchronized void resume() {
            stopping = false;
        }

        /**
         * Refuses new ticks, then waits up to {@code bound} in total for the in-flight ones. Returns the names of
         * the ticks still running when the bound is reached (empty = all finished).
         */
        List<String> stopAndAwait(Duration bound) {
            synchronized (this) {
                stopping = true;
            }
            long deadline = System.nanoTime() + bound.toNanos();
            for (Thread t : new ArrayList<>(inFlight.keySet())) {
                long left = deadline - System.nanoTime();
                if (left <= 0) {
                    break;
                }
                try {
                    t.join(Duration.ofNanos(left));
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    break;
                }
            }
            return inFlight.entrySet().stream().filter(e -> e.getKey().isAlive()).map(Map.Entry::getValue)
                    .sorted().toList();
        }
    }
}
