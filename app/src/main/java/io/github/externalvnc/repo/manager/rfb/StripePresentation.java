package io.github.externalvnc.repo.manager.rfb;

import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.function.LongConsumer;
import java.util.function.LongSupplier;

/** One wake for a provisional band. Recognized incomplete frames wait for coverage. */
final class StripePresentation {
    private final FrameStripeGroup group = new FrameStripeGroup();
    private final ScheduledExecutorService timer;
    private final LongSupplier clock;
    private final NativePlaneMetrics metrics;
    private final LongConsumer available;
    private ScheduledFuture<?> wake;
    private long wakeAt, ticket;

    StripePresentation(ScheduledExecutorService timer, LongSupplier clock, NativePlaneMetrics metrics,
                       LongConsumer available) {
        this.timer = timer;
        this.clock = clock;
        this.metrics = metrics;
        this.available = available;
    }

    synchronized boolean ready(FrameUpdateEvidence.Snapshot evidence, boolean damage, int height, long now) {
        if (timer == null || !damage) return true;
        var change = group.record(evidence.band(), height, now);
        metrics.stripe(change);
        if (!change.held()) {
            cancel();
            return true;
        }
        schedule(now, evidence.generation());
        return false;
    }

    synchronized boolean blocked() { return timer != null && group.blocked(clock.getAsLong()); }

    synchronized void reset() {
        group.reset();
        cancel();
    }

    private void schedule(long now, long generation) {
        long time = group.wakeAt();
        if (time == wakeAt) return;
        cancel();
        if (time == 0) return;
        wakeAt = time;
        long sequence = ticket;
        wake = timer.schedule(() -> timeout(sequence, generation), Math.max(0, time - now), TimeUnit.NANOSECONDS);
    }

    private void cancel() {
        ticket++;
        if (wake != null) wake.cancel(false);
        wake = null;
        wakeAt = 0;
    }

    private void timeout(long sequence, long generation) {
        synchronized (this) {
            if (sequence != ticket) return;
            wake = null;
            wakeAt = 0;
            long now = clock.getAsLong();
            if (group.blocked(now)) {
                schedule(now, generation);
                return;
            }
            metrics.stripeTimeout();
        }
        available.accept(generation);
    }
}
