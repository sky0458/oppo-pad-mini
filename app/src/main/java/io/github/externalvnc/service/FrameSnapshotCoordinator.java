package io.github.externalvnc.service;

import java.util.concurrent.Executor;
import java.util.function.BooleanSupplier;

/**
 * Single-flight bounded coordinator for L2 local complete-frame snapshot recovery (FR-05).
 *
 * <p>Guarantees at most one pending snapshot task per logical session, coalesces duplicate requests,
 * executes the bounded {@code tryLock} off the UI main thread, and enforces a finite timeout so
 * local snapshot recovery can never become an infinite wait point.
 */
final class FrameSnapshotCoordinator {
    static final long DEFAULT_TIMEOUT_MS = 4_000L;

    interface Callback {
        void onUnavailable(long epoch, long generation);
        void onTimedOut(long epoch, long generation);
    }

    private final Executor worker;
    private final SessionService.DelayScheduler scheduler;
    private final long timeoutMs;

    private boolean inFlight;
    private long activeToken;
    private long activeEpoch;
    private long activeGeneration;
    private Runnable cancelTimeout;

    FrameSnapshotCoordinator(Executor worker, SessionService.DelayScheduler scheduler) {
        this(worker, scheduler, DEFAULT_TIMEOUT_MS);
    }

    FrameSnapshotCoordinator(Executor worker, SessionService.DelayScheduler scheduler, long timeoutMs) {
        this.worker = worker;
        this.scheduler = scheduler;
        this.timeoutMs = Math.max(100L, timeoutMs);
    }

    /**
     * Requests a single-flight local full-frame snapshot for {@code (epoch, generation)}.
     * Duplicate calls for the same {@code (epoch, generation)} coalesce into the in-flight task.
     */
    synchronized boolean request(long epoch, long generation, BooleanSupplier trigger, Callback callback) {
        if (inFlight && activeEpoch == epoch && activeGeneration == generation) {
            return true; // Coalesce duplicate snapshot requests without spawning extra tasks.
        }
        cancelLocked();
        inFlight = true;
        activeEpoch = epoch;
        activeGeneration = generation;
        long token = ++activeToken;
        cancelTimeout = scheduler.schedule(timeoutMs, () -> handleTimeout(token, epoch, generation, callback));
        worker.execute(() -> {
            boolean accepted;
            try {
                accepted = trigger.getAsBoolean();
            } catch (RuntimeException error) {
                accepted = false;
            }
            if (!accepted) {
                boolean notify = false;
                synchronized (this) {
                    if (inFlight && activeToken == token) {
                        cancelLocked();
                        notify = true;
                    }
                }
                if (notify && callback != null) {
                    callback.onUnavailable(epoch, generation);
                }
            }
        });
        return true;
    }

    synchronized boolean markDelivered(long epoch, long generation) {
        if (!inFlight || activeEpoch != epoch || activeGeneration != generation) return false;
        cancelLocked();
        return true;
    }

    synchronized boolean isInFlight() {
        return inFlight;
    }

    synchronized void cancel() {
        cancelLocked();
    }

    private void handleTimeout(long token, long epoch, long generation, Callback callback) {
        boolean timedOut = false;
        synchronized (this) {
            if (inFlight && activeToken == token) {
                cancelLocked();
                timedOut = true;
            }
        }
        if (timedOut && callback != null) {
            callback.onTimedOut(epoch, generation);
        }
    }

    private void cancelLocked() {
        activeToken++;
        inFlight = false;
        if (cancelTimeout != null) {
            cancelTimeout.run();
            cancelTimeout = null;
        }
    }
}
