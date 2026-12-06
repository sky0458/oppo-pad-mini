package io.github.externalvnc.repo.manager.rfb;

import io.github.externalvnc.common.SessionMetrics;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.LongSupplier;

/** Combines Reader, lease and timer wakes for the current transport. */
final class CaptureRetry {
    private final AtomicBoolean waiting = new AtomicBoolean();
    private final AtomicBoolean armed = new AtomicBoolean(), exhausted = new AtomicBoolean();
    private final AtomicInteger timerWakes = new AtomicInteger();
    private final AtomicLong deferredSince = new AtomicLong(-1);
    private final Consumer<Runnable> timer;
    private final BooleanSupplier available;
    private final LongSupplier now;
    private final SessionMetrics.FrameTimings timings;
    private final Runnable notify;

    CaptureRetry(Consumer<Runnable> timer, BooleanSupplier available, LongSupplier now,
                 SessionMetrics.FrameTimings timings, Runnable notify) {
        this.timer = timer;
        this.available = available;
        this.now = now;
        this.timings = timings;
        this.notify = notify;
    }

    void waiting() { waiting.set(true); }

    void acquired() { waiting.set(false); }

    boolean consume() { return waiting.getAndSet(false); }

    void deferred() {
        deferredSince.compareAndSet(-1, now.getAsLong());
        if (timerWakes.get() >= 3) {
            if (exhausted.compareAndSet(false, true)) timings.captureRetryExhausted();
            return;
        }
        if (!armed.compareAndSet(false, true)) return;
        timer.accept(this::timedWake);
    }

    private void timedWake() {
        boolean wake = available.getAsBoolean() && consume();
        if (wake) timerWakes.incrementAndGet();
        armed.set(false);
        if (wake) notify.run();
    }

    void readerFinished() {
        timerWakes.set(0);
        exhausted.set(false);
    }

    void woke() {
        long start = deferredSince.get();
        if (start >= 0) timings.captureRetryWake(now.getAsLong() - start);
    }

    void delivered() { deferredSince.set(-1); }
}
