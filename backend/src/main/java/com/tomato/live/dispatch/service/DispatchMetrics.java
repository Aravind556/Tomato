package com.tomato.live.dispatch.service;

import com.tomato.live.dispatch.repository.DispatchQueue.PollResult;
import java.time.Instant;
import java.util.concurrent.atomic.LongAdder;
import org.springframework.stereotype.Component;

/**
 * In-memory dispatch counters of this instance for {@code GET /api/admin/metrics}. Queue sizes are sampled by the
 * delayed-retry poller (one script per second), so the metrics endpoint itself never calls Redis or Postgres; they
 * are null until the first sample (or in a process whose workers are disabled).
 */
@Component
public class DispatchMetrics {

    /** Read-only view. */
    public record Snapshot(Long queueLength, Long pendingEntries, Long delayedSize, Instant queueSampledAt,
                           long jobsHandled, long jobsObsolete, long jobFailures, long jobsClaimed,
                           long offersMade, long offersAccepted, long offersDeclined, long offersExpired,
                           long offersCancelled, long lateAccepts, long unpingedFallbacks, long retriesScheduled,
                           long retriesMoved, long reconciledJobs, long jobsDeadLettered,
                           long riderOrdersRepaired) {
    }

    private final LongAdder jobsHandled = new LongAdder();
    private final LongAdder jobsObsolete = new LongAdder();
    private final LongAdder jobFailures = new LongAdder();
    private final LongAdder jobsClaimed = new LongAdder();
    private final LongAdder offersMade = new LongAdder();
    private final LongAdder offersAccepted = new LongAdder();
    private final LongAdder offersDeclined = new LongAdder();
    private final LongAdder offersExpired = new LongAdder();
    private final LongAdder offersCancelled = new LongAdder();
    private final LongAdder lateAccepts = new LongAdder();
    private final LongAdder unpingedFallbacks = new LongAdder();
    private final LongAdder retriesScheduled = new LongAdder();
    private final LongAdder retriesMoved = new LongAdder();
    private final LongAdder reconciledJobs = new LongAdder();
    private final LongAdder jobsDeadLettered = new LongAdder();
    private final LongAdder riderOrdersRepaired = new LongAdder();
    private volatile Sample sample;

    private record Sample(long queueLength, long pendingEntries, long delayedSize, Instant at) {
    }

    void jobHandled(DispatchService.Outcome outcome) {
        jobsHandled.increment();
        if (outcome == DispatchService.Outcome.OBSOLETE) {
            jobsObsolete.increment();
        }
    }

    void jobFailed() {
        jobFailures.increment();
    }

    void jobsClaimed(int n) {
        jobsClaimed.add(n);
    }

    void offerMade(boolean pingedRider) {
        offersMade.increment();
        if (!pingedRider) {
            unpingedFallbacks.increment();
        }
    }

    void offerAccepted() {
        offersAccepted.increment();
    }

    void offerDeclined() {
        offersDeclined.increment();
    }

    void offersExpired(int n) {
        offersExpired.add(n);
    }

    void offersCancelled(int n) {
        offersCancelled.add(n);
    }

    void lateAccept() {
        lateAccepts.increment();
    }

    void retryScheduled() {
        retriesScheduled.increment();
    }

    void reconciled(int n) {
        reconciledJobs.add(n);
    }

    void jobDeadLettered() {
        jobsDeadLettered.increment();
    }

    /** {@code rider:{id}:orders} members added + removed by the repair. */
    void riderOrdersRepaired(long n) {
        riderOrdersRepaired.add(n);
    }

    void polled(PollResult r) {
        retriesMoved.add(r.moved());
        sample = new Sample(r.streamLength(), r.pendingEntries(), r.delayed(), Instant.now());
    }

    public Snapshot snapshot() {
        Sample s = sample;
        return new Snapshot(s == null ? null : s.queueLength(), s == null ? null : s.pendingEntries(),
                s == null ? null : s.delayedSize(), s == null ? null : s.at(), jobsHandled.sum(), jobsObsolete.sum(),
                jobFailures.sum(), jobsClaimed.sum(), offersMade.sum(), offersAccepted.sum(), offersDeclined.sum(),
                offersExpired.sum(), offersCancelled.sum(), lateAccepts.sum(), unpingedFallbacks.sum(),
                retriesScheduled.sum(), retriesMoved.sum(), reconciledJobs.sum(), jobsDeadLettered.sum(),
                riderOrdersRepaired.sum());
    }
}
