package io.github.externalvnc.repo.manager.rfb;

import io.github.externalvnc.common.BusinessException;
import java.io.InterruptedIOException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.BooleanSupplier;

/** A session's Readers may overlap on the wire. Only one transport owns its pixel budget. */
final class PixelResourceHandoff {
    enum Result { ADMITTED, CANCELLED, TIMED_OUT }

    private final long timeoutNs;
    private Object owner;

    PixelResourceHandoff() { this(TimeUnit.SECONDS.toNanos(2)); }

    PixelResourceHandoff(long timeoutNs) { this.timeoutNs = timeoutNs; }

    void enter(Object next, BooleanSupplier cancelled) throws InterruptedIOException {
        PixelResourceHandoff.Result admission;
        try {
            admission = acquire(next, cancelled);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            var error = new InterruptedIOException("Framebuffer handoff interrupted");
            error.initCause(interrupted);
            throw error;
        }
        if (admission == PixelResourceHandoff.Result.CANCELLED) throw retired();
        if (admission == PixelResourceHandoff.Result.TIMED_OUT) {
            throw new BusinessException(BusinessException.Code.FRAMEBUFFER_MEMORY_LIMIT,
                    new TimeoutException("Previous framebuffer owners did not release within the handoff deadline"));
        }
    }

    static InterruptedIOException retired() { return new InterruptedIOException("Framebuffer transport retired"); }

    synchronized Result acquire(Object next, BooleanSupplier cancelled) throws InterruptedException {
        long deadline = System.nanoTime() + timeoutNs;
        while (owner != null && owner != next && !cancelled.getAsBoolean()) {
            long remaining = deadline - System.nanoTime();
            if (remaining <= 0) return Result.TIMED_OUT;
            TimeUnit.NANOSECONDS.timedWait(this, remaining);
        }
        if (cancelled.getAsBoolean()) return Result.CANCELLED;
        owner = next;
        return Result.ADMITTED;
    }

    synchronized void release(Object ended) {
        if (owner != ended) return;
        owner = null;
        notifyAll();
    }

    synchronized void cancelled() {
        if (owner != null) notifyAll();
    }
}
