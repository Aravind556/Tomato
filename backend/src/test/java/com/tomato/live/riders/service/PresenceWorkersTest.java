package com.tomato.live.riders.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import java.time.Duration;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

/** Scheduled ticks run off the shared scheduler thread and never overlap with themselves. */
class PresenceWorkersTest {

    @Test
    void aTickWhosePreviousRunIsStillActiveIsSkippedAndTheNextOneRunsAgain() throws Exception {
        AtomicInteger runs = new AtomicInteger();
        CountDownLatch release = new CountDownLatch(1);
        CountDownLatch entered = new CountDownLatch(1);
        Runnable tick = PresenceWorkers.nonOverlapping("test", () -> {
            runs.incrementAndGet();
            entered.countDown();
            try {
                release.await(5, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        });

        long t0 = System.nanoTime();
        tick.run();
        assertThat((System.nanoTime() - t0) / 1_000_000).as("returns at once: work is on its own thread").isLessThan(1_000);
        assertThat(entered.await(5, TimeUnit.SECONDS)).isTrue();
        tick.run();
        tick.run();
        assertThat(runs.get()).as("skipped while the first run is active").isEqualTo(1);

        release.countDown();
        await().atMost(Duration.ofSeconds(5)).untilAsserted(() -> {
            tick.run();
            assertThat(runs.get()).isGreaterThanOrEqualTo(2);
        });
    }

    @Test
    void aFailingRunDoesNotBlockLaterRuns() {
        AtomicInteger runs = new AtomicInteger();
        Runnable tick = PresenceWorkers.nonOverlapping("failing", () -> {
            runs.incrementAndGet();
            throw new IllegalStateException("boom");
        });
        tick.run();
        await().atMost(Duration.ofSeconds(5)).untilAsserted(() -> {
            tick.run();
            assertThat(runs.get()).isGreaterThanOrEqualTo(3);
        });
    }

    // ------------------------------------------------------------------ shutdown

    @Test
    void shutdownWaitsForAnInFlightTickThatFinishesWithinTheBoundAndStartsNoNewTick() throws Exception {
        PresenceWorkers.Ticks ticks = new PresenceWorkers.Ticks();
        AtomicInteger runs = new AtomicInteger();
        AtomicInteger finished = new AtomicInteger();
        CountDownLatch entered = new CountDownLatch(1);
        Runnable tick = ticks.nonOverlapping("flush", () -> {
            runs.incrementAndGet();
            entered.countDown();
            try {
                Thread.sleep(300); // a tick that is busy for a moment when shutdown starts
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            finished.incrementAndGet();
        });
        tick.run();
        assertThat(entered.await(5, TimeUnit.SECONDS)).isTrue();

        long t0 = System.nanoTime();
        List<String> stillRunning = ticks.stopAndAwait(Duration.ofSeconds(5));
        long waitedMs = (System.nanoTime() - t0) / 1_000_000;

        assertThat(stillRunning).as("finished within the bound").isEmpty();
        assertThat(finished.get()).as("stop returned only after the in-flight tick completed").isEqualTo(1);
        assertThat(waitedMs).as("did not wait the whole bound").isLessThan(4_000);

        tick.run(); // the scheduler may still fire once after stop: refused
        Thread.sleep(100);
        assertThat(runs.get()).as("no new tick after stop").isEqualTo(1);
    }

    @Test
    void shutdownGivesUpAfterTheBoundAndReportsTheTicksStillRunning() throws Exception {
        PresenceWorkers.Ticks ticks = new PresenceWorkers.Ticks();
        CountDownLatch release = new CountDownLatch(1);
        CountDownLatch entered = new CountDownLatch(1);
        Runnable stuck = ticks.nonOverlapping("presence-reconcile", () -> {
            entered.countDown();
            try {
                release.await(10, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        });
        try {
            stuck.run();
            assertThat(entered.await(5, TimeUnit.SECONDS)).isTrue();

            long t0 = System.nanoTime();
            List<String> stillRunning = ticks.stopAndAwait(Duration.ofMillis(300));
            long waitedMs = (System.nanoTime() - t0) / 1_000_000;

            assertThat(stillRunning).containsExactly("presence-reconcile");
            assertThat(waitedMs).as("bounded wait").isBetween(250L, 3_000L);
        } finally {
            release.countDown();
        }
    }

    @Test
    void afterAResumeTicksRunAgain() {
        PresenceWorkers.Ticks ticks = new PresenceWorkers.Ticks();
        AtomicInteger runs = new AtomicInteger();
        Runnable tick = ticks.nonOverlapping("sweep", runs::incrementAndGet);
        assertThat(ticks.stopAndAwait(Duration.ofMillis(100))).isEmpty();
        tick.run();
        assertThat(runs.get()).isZero();
        ticks.resume();
        await().atMost(Duration.ofSeconds(5)).untilAsserted(() -> {
            tick.run();
            assertThat(runs.get()).isGreaterThanOrEqualTo(1);
        });
    }
}
