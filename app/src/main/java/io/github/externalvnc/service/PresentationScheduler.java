package io.github.externalvnc.service;

import java.util.concurrent.Executor;
import java.util.concurrent.TimeUnit;
import java.util.function.LongSupplier;

/** One wake and one materialized delivery. New pixels only mark work pending while an output is busy. */
final class PresentationScheduler<T> {
    interface Target<T> {
        boolean ready();
        T capture();
        void queued(T batch);
        boolean apply(T batch);
        void release(T batch, boolean applied);
        void due(long atNs);
        void failed(RuntimeException error);
    }

    @FunctionalInterface interface Timer {
        Runnable schedule(long delayNs, Runnable wake);
    }

    private static final long MIN_PRIORITY_INTERVAL_NS = TimeUnit.MILLISECONDS.toNanos(100);
    private final LongSupplier clock;
    private final Timer timer;
    private final Executor worker, ui;
    private final Target<T> target;
    private boolean pending, priority, running, closed;
    private int limit = 30;
    private long wakeId, lastDelivery = Long.MIN_VALUE, lastPriority = Long.MIN_VALUE;
    private Runnable cancelWake;
    private T queued;

    PresentationScheduler(LongSupplier clock, Timer timer,
                          Executor worker, Executor ui, Target<T> target) {
        this.clock = clock;
        this.timer = timer;
        this.worker = worker;
        this.ui = ui;
        this.target = target;
    }

    synchronized void request(boolean urgent) {
        if (closed) return;
        pending = true;
        priority |= urgent;
        if (urgent) cancelTimer();
        arm();
    }

    synchronized void limit(int fps) {
        if (limit == fps || closed) return;
        limit = Math.max(1, fps);
        cancelTimer();
        arm();
    }

    synchronized void suspend() {
        cancelTimer();
        target.due(0);
    }

    void close() {
        T discarded;
        synchronized (this) {
            closed = true;
            suspend();
            discarded = takeQueued();
        }
        if (discarded != null) target.release(discarded, false);
    }

    private void arm() {
        if (closed || running || cancelWake != null || !pending || !target.ready()) return;
        long now = clock.getAsLong();
        long interval = (1_000_000_000L + limit - 1) / limit;
        long due = priorityEligible(now) ? now : Math.max(now, lastDelivery + interval);
        long revision = ++wakeId;
        target.due(due);
        cancelWake = timer.schedule(due - now, () -> wake(revision));
    }

    private boolean priorityEligible(long now) {
        return priority && now >= lastPriority + MIN_PRIORITY_INTERVAL_NS;
    }

    private void cancelTimer() {
        wakeId++;
        if (cancelWake != null) cancelWake.run();
        cancelWake = null;
    }

    private void wake(long revision) {
        synchronized (this) {
            if (revision != wakeId || closed) return;
            cancelWake = null;
            if (!target.ready()) return;
            running = true;
            pending = false;
            if (priorityEligible(clock.getAsLong())) lastPriority = clock.getAsLong();
            priority = false;
        }
        try {
            worker.execute(this::capture);
        } catch (RuntimeException error) {
            target.failed(error);
            completed(0);
        }
    }

    private void capture() {
        T batch = null;
        try {
            if (readyForDelivery()) batch = target.capture();
            if (batch != null && queue(batch)) {
                submit();
                return;
            }
        } catch (RuntimeException error) {
            target.failed(error);
        }
        if (batch != null) target.release(batch, false);
        completed(0);
    }

    private synchronized boolean queue(T batch) {
        if (closed) return false;
        target.queued(batch);
        queued = batch;
        return true;
    }

    private synchronized T takeQueued() {
        T batch = queued;
        queued = null;
        return batch;
    }

    private void submit() {
        try {
            ui.execute(this::applyQueued);
        } catch (RuntimeException error) {
            T batch = takeQueued();
            if (batch != null) target.release(batch, false);
            target.failed(error);
            completed(0);
        }
    }

    private void applyQueued() {
        T batch = takeQueued();
        if (batch == null) return;
        long started = clock.getAsLong();
        boolean applied = false;
        try {
            applied = readyForDelivery() && target.apply(batch);
        } catch (RuntimeException error) {
            target.failed(error);
        } finally {
            target.release(batch, applied);
            completed(applied ? started : 0);
        }
    }

    private synchronized boolean readyForDelivery() { return !closed && target.ready(); }

    private synchronized void completed(long started) {
        if (started > 0) lastDelivery = started;
        running = false;
        target.due(0);
        arm();
    }
}
