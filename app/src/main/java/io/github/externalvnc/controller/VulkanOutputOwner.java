package io.github.externalvnc.controller;

import io.github.externalvnc.common.FrameDelivery;
import io.github.externalvnc.common.PresentationContinuation;
import java.util.Objects;
import java.util.concurrent.Executor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;
import java.util.function.LongSupplier;

/** One Surface producer and its proof-based retirement, independent of any captured frame.
 * The creator must be the persistent presentation worker. UI only fences and drains
 * synchronous calls; it never polls a fence or destroys Vulkan resources. */
final class VulkanOutputOwner implements VulkanSurfaceProducer {
    interface Backend extends VulkanLeasePump.Backend {
        int tryClose();
        default long stagingCapacity(long requested) { return requested; }
    }

    @FunctionalInterface interface Timer {
        void schedule(long delayNs, Runnable wake);
    }

    enum State { ACTIVE, RETIRING, CLOSED, BLOCKED }

    private static final long POLL_NS = TimeUnit.MILLISECONDS.toNanos(1);
    private static final long RETIRE_LIMIT_NS = TimeUnit.SECONDS.toNanos(2);
    private final Thread ownerThread = Thread.currentThread();
    private final VulkanLeasePump pump;
    private final Backend backend;
    private final Executor worker;
    private final Timer timer;
    private final LongSupplier clock;
    private final Runnable failure, invalidation;

    private enum Retirement { QUIET, INVALIDATED, FAILED }
    private final AtomicReference<State> state = new AtomicReference<>(State.ACTIVE);
    private final AtomicLong wake = new AtomicLong();

    VulkanOutputOwner(Backend backend, NativeSurfaceGeometry crop, long stagingBytes,
                      Executor worker, Timer timer, LongSupplier clock) {
        this(backend, crop, stagingBytes, worker, timer, clock, () -> { }, () -> { });
    }

    VulkanOutputOwner(Backend backend, NativeSurfaceGeometry crop, long stagingBytes,
                      Executor worker, Timer timer, LongSupplier clock, Runnable failure, Runnable invalidation) {
        this.backend = Objects.requireNonNull(backend);
        this.worker = Objects.requireNonNull(worker);
        this.timer = Objects.requireNonNull(timer);
        this.clock = Objects.requireNonNull(clock);
        this.failure = Objects.requireNonNull(failure);
        this.invalidation = Objects.requireNonNull(invalidation);
        pump = new VulkanLeasePump(backend, crop, stagingBytes);
    }

    @Override public State state() { return state.get(); }
    private boolean active() { return state.get() == State.ACTIVE; }

    @Override public synchronized PresentationContinuation start(FrameDelivery delivery, BooleanSupplier current) {
        if (!active()) return Rejected.INSTANCE;
        return new Guarded(VulkanWorkerContinuation.start(pump, delivery,
                () -> active() && current.getAsBoolean()), current);
    }

    private final class Guarded implements PresentationContinuation {
        private final PresentationContinuation delegate;
        private final BooleanSupplier current;

        Guarded(PresentationContinuation delegate, BooleanSupplier current) {
            this.delegate = delegate;
            this.current = current;
        }

        @Override public Step advance() {
            Step result;
            try {
                synchronized (VulkanOutputOwner.this) {
                    if (!active()) return Step.FAILED;
                    result = delegate.advance();
                }
            } catch (RuntimeException | LinkageError failure) {
                fail();
                throw failure;
            }
            if (result == Step.FAILED) {
                if (current.getAsBoolean()) fail();
                else invalidate();
            }
            return active() ? result : Step.FAILED;
        }

        @Override public void cancel() { fail(); }
        @Override public void invalidate() { retire(Retirement.INVALIDATED); }
        @Override public void abandon() { fail(); }
    }

    /** May be called from UI or worker. CAS fences admission before the drain.
     * The actual Native owner remains held until tryClose proves retirement. */
    @Override public void retire() { retire(Retirement.QUIET); }

    @Override public void fail() { retire(Retirement.FAILED); }

    private void retire(Retirement reason) {
        boolean first = state.compareAndSet(State.ACTIVE, State.RETIRING);
        synchronized (this) {
            if (!first) return;
            // Synchronous advances have exited. No borrowed Lease can be retained.
            pump.abandon();
        }
        try {
            dispatch(this::beginRetirement);
        } finally {
            if (reason == Retirement.FAILED) failure.run();
            else if (reason == Retirement.INVALIDATED) invalidation.run();
        }
    }

    private void dispatch(Runnable operation) {
        try {
            worker.execute(operation);
        } catch (RuntimeException | LinkageError rejected) {
            block();
        }
    }

    private boolean onOwner() {
        if (state.get() != State.RETIRING) return false;
        if (Thread.currentThread() == ownerThread) return true;
        block();
        return false;
    }

    private void beginRetirement() {
        if (!onOwner()) return;
        try {
            long started = clock.getAsLong();
            pump.cancel();
            closeOrPoll(started);
        } catch (RuntimeException | LinkageError failure) {
            block();
        }
    }

    private void closeOrPoll(long started) {
        if (!onOwner()) return;
        try {
            int result = backend.tryClose();
            if (result == VulkanSurfaceSession.OK) {
                state.compareAndSet(State.RETIRING, State.CLOSED);
            } else if (result == VulkanSurfaceSession.BUSY && clock.getAsLong() - started < RETIRE_LIMIT_NS) {
                long ticket = wake.incrementAndGet();
                timer.schedule(POLL_NS, () -> wake(ticket, started));
            } else {
                block();
            }
        } catch (RuntimeException | LinkageError failure) {
            block();
        }
    }

    private void wake(long ticket, long started) {
        if (!wake.compareAndSet(ticket, ticket + 1) || state.get() != State.RETIRING) return;
        dispatch(() -> closeOrPoll(started));
    }

    private void block() {
        // Never clear the Native handle, force destruction, or report CLOSED on
        // timeout, invalid status, worker loss or unproven driver completion.
        state.compareAndSet(State.RETIRING, State.BLOCKED);
    }
}
