package io.github.externalvnc.domain;

import java.util.function.DoubleSupplier;

/** Monotonic retry budget for one sequence of failures. */
public final class ReconnectBudget {
    private static final int[] DELAYS_SECONDS = {1, 2, 4, 8, 15, 30};
    private static final long SECOND = 1_000_000_000L;
    public static final int MAX_ATTEMPTS = DELAYS_SECONDS.length;
    private final DoubleSupplier jitter;
    private boolean running;
    private long deadline;
    private int attempts;
    private long pausedAt = -1;

    public ReconnectBudget(DoubleSupplier jitter) { this.jitter = jitter; }

    public synchronized void begin(long now) {
        if (running) return;
        running = true;
        deadline = now + 120 * SECOND;
    }

    public synchronized void reset() {
        running = false;
        deadline = 0;
        attempts = 0;
        pausedAt = -1;
    }

    public synchronized boolean running() { return running; }
    public synchronized int attempts() { return attempts; }
    public synchronized long deadline() { return deadline; }
    public synchronized boolean expired(long now) { return running && currentTime(now) >= deadline; }
    public synchronized boolean canAttempt(long now) { return running && !expired(now) && attempts < MAX_ATTEMPTS; }

    public synchronized long nextDelay(long now) {
        if (!canAttempt(now)) return -1;
        long duration = Math.round(DELAYS_SECONDS[attempts] * SECOND * (.8 + .4 * jitter.getAsDouble()));
        return Math.min(duration, deadline - currentTime(now));
    }

    public synchronized void attempted() { attempts++; }

    public synchronized void pause(long now) {
        if (running && pausedAt < 0) pausedAt = now;
    }

    public synchronized void resume(long now) {
        if (pausedAt < 0) return;
        deadline += Math.max(0, now - pausedAt);
        pausedAt = -1;
    }

    private long currentTime(long now) { return pausedAt < 0 ? now : pausedAt; }
}
