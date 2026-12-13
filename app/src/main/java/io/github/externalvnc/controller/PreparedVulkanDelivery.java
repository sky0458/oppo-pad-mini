package io.github.externalvnc.controller;

import io.github.externalvnc.common.FrameDelivery;
import io.github.externalvnc.common.PresentationContinuation;
import java.util.concurrent.Executor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.LongSupplier;

/** Drives the existing scheduler-owned special-frame Lease after UI output preparation.
 * Only the original worker advances; the timer merely dispatches. This class never
 * finishes a Lease, reports pixels to UI, or waits for a driver fence. */
final class PreparedVulkanDelivery {
    @FunctionalInterface interface Timer {
        void schedule(long delayNs, Runnable wake);
    }

    /** -1 is stale identity, -2 is failure, zero is logical no-op. */
    record Outcome(long bytes, long durationNs, Throwable error) { }

    private static final int MAX_STEPS = 8;
    private static final long POLL_NS = TimeUnit.MICROSECONDS.toNanos(250);
    private static final long LIMIT_NS = TimeUnit.MILLISECONDS.toNanos(250);
    private final Thread ownerThread = Thread.currentThread();
    private final FrameDelivery lease;
    private PresentationContinuation continuation;
    private final NativeSurfaceTarget target;
    private final BooleanSupplier current;
    private final Executor worker;
    private final Timer timer;
    private final LongSupplier clock;
    private final Consumer<Outcome> done;
    private long started;
    private final AtomicLong wakeTicket = new AtomicLong();
    private final AtomicBoolean completed = new AtomicBoolean();

    PreparedVulkanDelivery(FrameDelivery lease, PresentationContinuation continuation,
                           BooleanSupplier current, Executor worker, Timer timer,
                           LongSupplier clock, Consumer<Outcome> done) {
        this(lease, continuation, null, current, worker, timer, clock, done);
    }

    PreparedVulkanDelivery(FrameDelivery lease, NativeSurfaceTarget target,
                           BooleanSupplier current, Executor worker, Timer timer,
                           LongSupplier clock, Consumer<Outcome> done) {
        this(lease, null, target, current, worker, timer, clock, done);
    }

    private PreparedVulkanDelivery(FrameDelivery lease, PresentationContinuation continuation,
                                   NativeSurfaceTarget target, BooleanSupplier current, Executor worker,
                                   Timer timer, LongSupplier clock, Consumer<Outcome> done) {
        this.lease = lease;
        this.continuation = continuation;
        this.target = target;
        this.current = current;
        this.worker = worker;
        this.timer = timer;
        this.clock = clock;
        this.done = done;
        started = clock.getAsLong();
    }

    void run() {
        if (completed.get()) return;
        if (Thread.currentThread() != ownerThread) {
            finish(outcome(-2, new IllegalStateException("Foreign prepared Vulkan worker")), true);
            return;
        }
        Outcome result;
        try {
            if (!prepare()) return;
            var step = advanceBounded();
            if (step == PresentationContinuation.Step.PROGRESS || step == PresentationContinuation.Step.BUSY) {
                delay(step == PresentationContinuation.Step.BUSY ? POLL_NS : 0);
                return;
            }
            result = terminal(step);
        } catch (RuntimeException | LinkageError | OutOfMemoryError error) {
            result = outcome(-2, error);
        }
        finish(result, false);
    }

    /** Cold handoff may wait for proven retirement, never by blocking the owner worker.
     * Flight timing begins after a successful cold open, as on the previous route. */
    private boolean prepare() {
        if (continuation != null) return true;
        if (!live()) {
            finish(outcome(current.getAsBoolean() ? -2 : -1, null), false);
            return false;
        }
        var state = target.prepareGpuStep(worker, current);
        if (state == VulkanSurfaceProducer.Preparation.BUSY) {
            delay(POLL_NS);
            return false;
        }
        if (state != VulkanSurfaceProducer.Preparation.READY) {
            finish(outcome(-1, null), false);
            return false;
        }
        continuation = target.continueWorker(lease, current);
        if (continuation == null) throw new IllegalStateException("Missing selected GPU producer");
        started = clock.getAsLong();
        return true;
    }

    private PresentationContinuation.Step advanceBounded() {
        for (int i = 0; i < MAX_STEPS; i++) {
            if (!live()) return PresentationContinuation.Step.FAILED;
            var step = continuation.advance();
            if (step != PresentationContinuation.Step.PROGRESS) return step;
        }
        return PresentationContinuation.Step.PROGRESS;
    }

    private boolean live() {
        return current.getAsBoolean() && clock.getAsLong() - started < LIMIT_NS;
    }

    private Outcome terminal(PresentationContinuation.Step step) {
        if (!current.getAsBoolean()) return outcome(-1, null);
        if (step == PresentationContinuation.Step.APPLIED && live()) {
            long bytes = lease.gpuUploadedBytes();
            if (bytes >= 0) return outcome(bytes, null);
        }
        return outcome(-2, new IllegalStateException("Prepared Vulkan frame unconfirmed or timed out"));
    }

    private Outcome outcome(long bytes, Throwable error) {
        return new Outcome(bytes, Math.max(0, clock.getAsLong() - started), error);
    }

    private void delay(long ns) {
        long ticket = wakeTicket.incrementAndGet();
        timer.schedule(ns, () -> dispatch(ticket));
    }

    private void dispatch(long ticket) {
        if (!wakeTicket.compareAndSet(ticket, ticket + 1) || completed.get()) return;
        try {
            worker.execute(this::run);
        } catch (RuntimeException | LinkageError rejected) {
            finish(outcome(-2, rejected), true);
        }
    }

    private void finish(Outcome result, boolean abandoned) {
        if (!completed.compareAndSet(false, true)) return;
        try {
            if (result.bytes() < 0 && continuation != null) {
                if (abandoned) continuation.abandon();
                else if (result.bytes() == -1) continuation.invalidate();
                else continuation.cancel();
            }
        } finally {
            done.accept(result);
        }
    }
}
