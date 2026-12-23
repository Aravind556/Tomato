package com.tomato.live.dispatch.service;

import com.tomato.live.common.config.AppProperties;
import com.tomato.live.common.redis.RedisCircuitBreaker;
import com.tomato.live.common.redis.StreamReadConnections;
import com.tomato.live.dispatch.repository.DispatchQueue;
import java.io.IOException;
import java.net.InetAddress;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;
import java.util.function.UnaryOperator;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnExpression;
import org.springframework.context.SmartLifecycle;
import org.springframework.data.redis.connection.RedisConnection;
import org.springframework.stereotype.Component;

/**
 * Runs the dispatch workers of this process (step 5): {@code app.dispatch.workers} stream consumers (default 8),
 * the expiry sweeper, the delayed-retry poller, the reconciler and the {@code rider:{id}:orders} repair, each on its
 * own virtual thread. Not created when {@code app.workers.enabled=false} (no background workers at all) or
 * {@code app.dispatch.enabled=false} (an instance that serves the API but leaves dispatch to others: READY jobs are
 * still enqueued after commit).
 * <p>
 * Consumers: each owns one connection from the consumers' own connection factory ({@link StreamReadConnections},
 * command timeout {@code consumer-command-timeout} 2 s, well above the {@code read-block} BLOCK) for its blocking
 * XREADGROUP; every other Redis call keeps the shared 300 ms timeout and the breaker. While the Redis breaker is not
 * CLOSED a consumer does not read and waits {@code breaker-open-wait}; after a failure it backs off
 * {@code consumer-backoff-initial} doubling to {@code consumer-backoff-max}. The blocking read is never routed
 * through the breaker, so an idle BLOCK never counts as a Redis failure.
 * <p>
 * Consumer names are stable per instance: {@code <consumer-prefix>-<index>}, the prefix defaulting to the host
 * name, so a restarted process reuses its names (and finds its own leftover pending entries) instead of adding new
 * consumers to the group on every start. On a clean stop each consumer removes itself from the group when it has no
 * pending entries ({@code XGROUP DELCONSUMER} in one atomic script with the check). A consumer of a crashed process
 * stays listed until its name is reused; its pending entries are claimed (XAUTOCLAIM) by a live consumer.
 * <p>
 * The periodic tasks run with a fixed delay ({@code expiry-sweep-interval}, {@code delayed-poll-interval},
 * {@code reconcile-interval}, {@code rider-orders-repair-interval}); waits use a stop latch, never
 * {@code Thread.interrupt} (interrupting a virtual thread in a JDBC socket read would close the pooled connection).
 * <p>
 * Shutdown (first lifecycle phase, like the presence workers): no new poll or tick starts, a consumer leaves its
 * BLOCK within {@code read-block}, and stop waits up to {@code worker-shutdown-timeout} in total. A job being
 * handled at that moment either finishes (and is acknowledged) or stays pending and is claimed after restart.
 */
@Component
@ConditionalOnExpression("${app.workers.enabled:true} and ${app.dispatch.enabled:true}")
public class DispatchWorkers implements SmartLifecycle {

    private static final Logger log = LoggerFactory.getLogger(DispatchWorkers.class);

    private final DispatchService dispatch;
    private final DispatchMaintenance maintenance;
    private final DispatchQueue queue;
    private final RedisCircuitBreaker breaker;
    private final DispatchMetrics metrics;
    private final StreamReadConnections connections;
    private final AppProperties.Dispatch config;
    /** This instance's consumer-name prefix in the group (stable across restarts on the same host). */
    private final String consumerPrefix;

    private final List<Thread> threads = new ArrayList<>();
    private volatile CountDownLatch stopSignal = new CountDownLatch(0);
    private volatile boolean running;

    public DispatchWorkers(DispatchService dispatch, DispatchMaintenance maintenance, DispatchQueue queue,
                           RedisCircuitBreaker breaker, DispatchMetrics metrics, StreamReadConnections connections,
                           AppProperties properties) {
        this.dispatch = dispatch;
        this.maintenance = maintenance;
        this.queue = queue;
        this.breaker = breaker;
        this.metrics = metrics;
        this.connections = connections;
        this.config = properties.dispatch();
        this.consumerPrefix = consumerPrefix(config.consumerPrefix(), System.getenv("HOSTNAME"), System::getenv);
    }

    /**
     * The configured prefix, else the host name ({@code HOSTNAME}, then the resolved local host name), sanitized to
     * {@code [A-Za-z0-9._-]}, at most 64 chars; {@code "dispatcher"} when nothing usable is found.
     */
    static String consumerPrefix(String configured, String hostnameEnv, UnaryOperator<String> env) {
        String raw = configured != null && !configured.isBlank() ? configured : hostnameEnv;
        if (raw == null || raw.isBlank()) {
            String computer = env.apply("COMPUTERNAME");
            raw = computer != null && !computer.isBlank() ? computer : localHostName();
        }
        String clean = raw == null ? "" : raw.replaceAll("[^A-Za-z0-9._-]", "_");
        if (clean.length() > 64) {
            clean = clean.substring(0, 64);
        }
        return clean.isBlank() ? "dispatcher" : clean;
    }

    private static String localHostName() {
        try {
            return InetAddress.getLocalHost().getHostName();
        } catch (IOException | RuntimeException e) {
            return null;
        }
    }

    String consumerPrefix() {
        return consumerPrefix;
    }

    // ------------------------------------------------------------------ lifecycle

    @Override
    public synchronized void start() {
        if (running) {
            return;
        }
        CountDownLatch stop = new CountDownLatch(1);
        stopSignal = stop;
        running = true;
        try {
            queue.ensureGroup();
        } catch (RuntimeException e) {
            // the consumers create it on their first poll
            log.warn("event=dispatch_group_create_failed type={} retry=on_first_poll", e.getClass().getSimpleName());
        }
        Supplier<RedisConnection> readConnections = connections::getConnection;
        for (int i = 0; i < config.workers(); i++) {
            JobConsumer consumer = new JobConsumer(consumerPrefix + "-" + i, i == 0, dispatch, queue, breaker,
                    metrics, readConnections, System::nanoTime, config);
            threads.add(Thread.ofVirtual().name("dispatch-consumer-" + i).start(() -> consume(consumer, stop)));
        }
        threads.add(periodic("dispatch-expiry", config.expirySweepInterval(), maintenance::expiryTick, stop));
        threads.add(periodic("dispatch-delayed", config.delayedPollInterval(), maintenance::pollTick, stop));
        threads.add(periodic("dispatch-reconcile", config.reconcileInterval(), maintenance::reconcileTick, stop));
        threads.add(periodic("dispatch-rider-orders-repair", config.riderOrdersRepairInterval(),
                maintenance::riderOrdersRepairTick, stop));
        log.info("event=dispatch_workers_started consumers={} consumer_names={}-0..{} read_timeout_ms={}",
                config.workers(), consumerPrefix, config.workers() - 1, connections.commandTimeout().toMillis());
    }

    @Override
    public synchronized void stop() {
        if (!running) {
            return;
        }
        running = false;
        stopSignal.countDown();
        long deadline = System.nanoTime() + config.workerShutdownTimeout().toNanos();
        List<String> stillRunning = new ArrayList<>();
        for (Thread t : threads) {
            long left = deadline - System.nanoTime();
            try {
                if (left > 0) {
                    t.join(Duration.ofNanos(left));
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            if (t.isAlive()) {
                stillRunning.add(t.getName());
            }
        }
        threads.clear();
        if (stillRunning.isEmpty()) {
            log.info("event=dispatch_workers_stopped in_flight_left=0");
        } else {
            log.warn("event=dispatch_workers_stop_timeout waited_ms={} still_running={}",
                    config.workerShutdownTimeout().toMillis(), stillRunning);
        }
    }

    @Override
    public boolean isRunning() {
        return running;
    }

    @Override
    public int getPhase() {
        return SmartLifecycle.DEFAULT_PHASE;
    }

    // ------------------------------------------------------------------ loops

    private void consume(JobConsumer consumer, CountDownLatch stop) {
        try {
            while (stop.getCount() > 0) {
                JobConsumer.PollOutcome outcome;
                try {
                    outcome = consumer.pollOnce();
                } catch (RuntimeException | Error e) {
                    log.error("event=dispatch_consumer_crashed consumer={}", consumer.name(), e);
                    outcome = JobConsumer.PollOutcome.FAILED;
                }
                Duration wait = switch (outcome) {
                    case SKIPPED_REDIS_UNAVAILABLE -> config.breakerOpenWait();
                    case FAILED -> consumer.backoff();
                    case IDLE, HANDLED -> Duration.ZERO;
                };
                if (!wait.isZero() && await(stop, wait)) {
                    break;
                }
            }
        } finally {
            consumer.retire();
        }
    }

    private static Thread periodic(String name, Duration interval, Runnable tick, CountDownLatch stop) {
        return Thread.ofVirtual().name(name).start(() -> {
            while (!await(stop, interval)) {
                try {
                    tick.run();
                } catch (RuntimeException e) {
                    // ticks log their own failures; reaching this is a bug in a tick's error handling
                    log.error("event=dispatch_tick_failed task={}", name, e);
                }
            }
        });
    }

    /** Waits up to {@code d}; true when stop was signalled. */
    private static boolean await(CountDownLatch stop, Duration d) {
        try {
            return stop.await(d.toMillis(), TimeUnit.MILLISECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return true;
        }
    }
}
