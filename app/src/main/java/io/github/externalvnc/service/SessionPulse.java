package io.github.externalvnc.service;

import java.util.function.BooleanSupplier;
import java.util.function.LongSupplier;

/** Repeats work on the supplied lane and retires callbacks that have already left the timer. */
final class SessionPulse {
    private final LongSupplier intervalMs;
    private final SessionService.DelayScheduler timers;
    private final BooleanSupplier active;
    private final Runnable work;
    private long revision;
    private Runnable pending;

    SessionPulse(long intervalMs, SessionService.DelayScheduler timers, BooleanSupplier active, Runnable work) {
        this(() -> intervalMs, timers, active, work);
    }

    SessionPulse(LongSupplier intervalMs, SessionService.DelayScheduler timers, BooleanSupplier active, Runnable work) {
        this.intervalMs = intervalMs;
        this.timers = timers;
        this.active = active;
        this.work = work;
    }

    synchronized void start() {
        if (pending != null || !active.getAsBoolean()) return;
        long token = ++revision;
        pending = timers.schedule(intervalMs.getAsLong(), () -> tick(token));
    }

    synchronized void stop() {
        revision++;
        if (pending != null) pending.run();
        pending = null;
    }

    synchronized void restart() {
        stop();
        start();
    }

    private void tick(long token) {
        synchronized (this) {
            if (revision != token) return;
            pending = null;
        }
        if (!active.getAsBoolean()) return;
        work.run();
        synchronized (this) {
            if (revision == token) start();
        }
    }
}
