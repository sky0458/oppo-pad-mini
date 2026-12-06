package io.github.externalvnc.repo.manager.rfb;

import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;

/** A session's Readers may overlap on the wire. Only one transport owns its pixel budget. */
final class PixelResourceHandoff {
    enum Result { ADMITTED, CANCELLED, TIMED_OUT }

    private final long timeoutNs;
    private Object owner;

    PixelResourceHandoff() { this(TimeUnit.SECONDS.toNanos(2)); }

    PixelResourceHandoff(long timeoutNs) { this.timeoutNs = timeoutNs; }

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

    synchronized void cancelled() { notifyAll(); }
}
