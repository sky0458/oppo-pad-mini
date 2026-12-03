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

    public ReconnectBudget(DoubleSupplier jitter) { this.jitter = jitter; }

    public void begin(long now) {
        if (running) return;
        running = true;
        deadline = now + 120 * SECOND;
    }

    public void reset() {
        running = false;
        deadline = 0;
        attempts = 0;
    }

    public boolean running() { return running; }
    public int attempts() { return attempts; }
    public long deadline() { return deadline; }
    public boolean expired(long now) { return running && now >= deadline; }
    public boolean canAttempt(long now) { return running && !expired(now) && attempts < MAX_ATTEMPTS; }

    public long nextDelay(long now) {
        if (!canAttempt(now)) return -1;
        long duration = Math.round(DELAYS_SECONDS[attempts] * SECOND * (.8 + .4 * jitter.getAsDouble()));
        return Math.min(duration, deadline - now);
    }

    public void attempted() { attempts++; }
}
