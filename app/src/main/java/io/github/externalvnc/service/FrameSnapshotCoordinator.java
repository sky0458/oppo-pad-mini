package io.github.externalvnc.service;

import java.util.concurrent.Executor;
import io.github.externalvnc.common.OperationIdentity;
import java.util.Objects;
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
    private OperationIdentity activeIdentity;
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
        return request(epoch, generation, null, trigger, callback);
    }

    synchronized boolean request(OperationIdentity identity, BooleanSupplier trigger, Callback callback) {
        return request(identity.session().transportEpoch(), identity.frame().frameGeneration(),
                identity, trigger, callback);
    }

    private boolean request(long epoch, long generation, OperationIdentity identity,
                            BooleanSupplier trigger, Callback callback) {
        if (inFlight && activeEpoch == epoch && activeGeneration == generation
                && Objects.equals(activeIdentity, identity)) return true;
        cancelLocked();
        activeIdentity = identity;
        inFlight = true;
        activeEpoch = epoch;
        activeGeneration = generation;
        long token = ++activeToken;
        cancelTimeout = scheduler.schedule(timeoutMs, () -> handleTimeout(token, epoch, generation, callback));
        worker.execute(() -> runSnapshot(token, epoch, generation, trigger, callback));
        return true;
    }

    private void runSnapshot(long token, long epoch, long generation, BooleanSupplier trigger, Callback callback) {
        synchronized (this) {
            if (!inFlight || activeToken != token) return;
        }
        boolean accepted;
        try {
            accepted = trigger.getAsBoolean();
        } catch (RuntimeException error) {
            accepted = false;
        }
        if (accepted) return;
        synchronized (this) {
            if (!inFlight || activeToken != token) return;
            cancelLocked();
        }
        if (callback != null) callback.onUnavailable(epoch, generation);
    }

    synchronized boolean markDelivered(long epoch, long generation) { return markDelivered(epoch, generation, null); }

    synchronized boolean markDelivered(long epoch, long generation, OperationIdentity source) {
        if (!inFlight || activeEpoch != epoch || activeGeneration != generation
                || !Objects.equals(source, activeIdentity)) return false;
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
        activeIdentity = null;
        if (cancelTimeout != null) {
            cancelTimeout.run();
            cancelTimeout = null;
        }
    }
}
