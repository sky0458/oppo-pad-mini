package io.github.externalvnc.common;

import java.util.concurrent.Executor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BooleanSupplier;
import java.util.function.LongSupplier;

/** A single, worker-confined continuation driver for attached and first-frame Vulkan delivery.
 * The timer only dispatches, never calls a backend. The caller owns exact lease retirement. */
public final class PresentationFlightRunner implements Runnable {
    @FunctionalInterface public interface Timer { void schedule(long delayNs, Runnable wake); }

    public enum State { PROVED, STALE, FAILED }

    @FunctionalInterface public interface Finished { void accept(Completion result, Throwable failure); }

    public record Completion(State state, long durationNs) {
        public boolean applied() { return state == State.PROVED; }
    }

    private static final int MAX_STEPS = 8;
    private static final long LIMIT_NS = TimeUnit.MILLISECONDS.toNanos(250);
    private static final long POLL_INITIAL_NS = 100_000, POLL_SECOND_NS = 150_000, POLL_MAX_NS = 250_000;
    private final Thread owner = Thread.currentThread();
    private final PresentationContinuation flight;
    private final BooleanSupplier current;
    private final Executor worker;
    private final Timer timer;
    private final LongSupplier clock;
    private final Finished done;
    private final AtomicLong wake = new AtomicLong();
    private final AtomicBoolean finished = new AtomicBoolean();
    private long started;
    private int busyStreak;
    private boolean attached;

    public PresentationFlightRunner(PresentationContinuation flight, BooleanSupplier current, Executor worker,
                                    Timer timer, LongSupplier clock, Finished done) {
        this.flight = flight;
        this.current = current;
        this.worker = worker;
        this.timer = timer;
        this.clock = clock;
        this.done = done;
        started = clock.getAsLong();
    }

    @Override public void run() {
        if (finished.get()) return;
        if (Thread.currentThread() != owner) {
            finish(State.FAILED, new IllegalStateException("Foreign presentation worker"), true);
            return;
        }
        PresentationContinuation.Step step;
        try {
            step = advanceBounded();
            if (step == PresentationContinuation.Step.PROGRESS || step == PresentationContinuation.Step.BUSY) {
                delay(step == PresentationContinuation.Step.BUSY ? nextPoll() : 0);
                return;
            }
        } catch (RuntimeException | LinkageError | OutOfMemoryError failure) {
            finish(current.getAsBoolean() ? State.FAILED : State.STALE, failure, false);
            return;
        }
        finish(terminal(step), null, false);
    }

    private boolean inTime() { return clock.getAsLong() - started < LIMIT_NS; }

    private PresentationContinuation.Step advanceBounded() {
        for (int step = 0; step < MAX_STEPS; step++) {
            if (!current.getAsBoolean() || !inTime()) return PresentationContinuation.Step.FAILED;
            var result = flight.advance();
            if (result == PresentationContinuation.Step.ATTACHED) {
                // Preserve a bounded cold handoff and a separate (once-only) draw budget.
                if (attached || !inTime()) return PresentationContinuation.Step.FAILED;
                attached = true;
                started = clock.getAsLong();
            } else if (result != PresentationContinuation.Step.PROGRESS) return result;
            busyStreak = 0;
        }
        return PresentationContinuation.Step.PROGRESS;
    }

    private State terminal(PresentationContinuation.Step step) {
        if (!current.getAsBoolean()) return State.STALE;
        return step == PresentationContinuation.Step.APPLIED && inTime()
                ? State.PROVED : State.FAILED;
    }

    private long nextPoll() {
        int attempt = busyStreak++;
        if (attempt == 0) return POLL_INITIAL_NS;
        return attempt == 1 ? POLL_SECOND_NS : POLL_MAX_NS;
    }

    private void delay(long ns) {
        long ticket = wake.incrementAndGet();
        timer.schedule(ns, () -> dispatch(ticket));
    }

    private void dispatch(long ticket) {
        if (!wake.compareAndSet(ticket, ticket + 1) || finished.get()) return;
        try { worker.execute(this); }
        catch (java.util.concurrent.RejectedExecutionException rejected) {
            finish(State.FAILED, rejected, true);
        }
    }

    private void finish(State state, Throwable failure, boolean abandoned) {
        if (!finished.compareAndSet(false, true)) return;
        try {
            if (abandoned) flight.abandon();
            else if (state == State.STALE) flight.invalidate();
            else if (state != State.PROVED) flight.cancel();
        } finally {
            done.accept(new Completion(state, Math.max(0, clock.getAsLong() - started)), failure);
        }
    }
}
