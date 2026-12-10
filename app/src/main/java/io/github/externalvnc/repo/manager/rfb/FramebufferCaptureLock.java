package io.github.externalvnc.repo.manager.rfb;

import io.github.externalvnc.common.SessionMetrics;

/** Reports one capture's total wait and hold times across its short lock acquisitions. */
final class FramebufferCaptureLock implements AutoCloseable {
    private final FramebufferState framebuffer;
    private final CaptureRetry retry;
    private final SessionMetrics.FrameTimings timings;
    private long waitNs, heldNs, enteredAt;
    private boolean locked, deferred, timedOut;

    FramebufferCaptureLock(FramebufferState framebuffer, CaptureRetry retry, SessionMetrics.FrameTimings timings) {
        this.framebuffer = framebuffer;
        this.retry = retry;
        this.timings = timings;
    }

    boolean acquire() {
        long started = System.nanoTime();
        retry.waiting();
        try {
            locked = framebuffer.tryLock(40);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            return false;
        }
        enteredAt = System.nanoTime();
        waitNs += enteredAt - started;
        if (!locked) {
            timedOut = deferred = true;
            return false;
        }
        if (framebuffer.updateInProgress()) {
            deferred = true;
            timings.captureDeferred();
            return false;
        }
        retry.acquired();
        return true;
    }

    void unlock() {
        if (!locked) return;
        heldNs += System.nanoTime() - enteredAt;
        framebuffer.unlock();
        locked = false;
    }

    void budgetDeferred() {
        deferred = true;
        retry.waiting();
        timings.budgetDeferred();
    }

    boolean deferred() { return deferred; }

    @Override public void close() {
        unlock();
        if (timedOut) timings.captureLockMissed(waitNs, heldNs);
        else if (heldNs > 0) timings.recordLock(waitNs, heldNs, false);
        if (deferred) retry.deferred();
    }
}
