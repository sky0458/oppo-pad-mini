package io.github.externalvnc.service;

import io.github.externalvnc.common.PresentationContinuation;
import java.util.concurrent.Executor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.LongSupplier;

/** Coordinates one capture and its delivery against a monotonic presentation deadline. */
final class PresentationScheduler<T> {
    interface Target<T> {
        boolean ready();
        T capture();
        void queued(T batch);
        boolean apply(T batch);
        default void applyAsync(T batch, Executor worker, java.util.function.Consumer<Boolean> done) {
            done.accept(apply(batch));
        }
        default boolean workerReady() { return false; }
        default boolean workerEligible(T batch) { return false; }
        default boolean applyWorker(T batch) { return false; }
        /** Optional resumable backend; scheduler remains the sole Lease retirement owner. */
        default PresentationContinuation workerContinuation(T batch) { return null; }
        default boolean workerRelease(T batch) { return false; }
        void release(T batch, boolean applied);
        /** Retire exactly once and return the final logical acknowledgement, not merely Post success. */
        default boolean releaseAccepted(T batch, boolean applied) {
            release(batch, applied);
            return applied;
        }

        /** Dispatch a native lease release without making the UI wait for the producer.
         * The completion owns the scheduler transition even if submission is rejected. */
        default void dispatchRelease(T batch, Executor worker, boolean applied,
                                     java.util.function.Consumer<Boolean> complete) {
            Runnable retire = () -> {
                boolean acknowledged = false;
                try {
                    if (batch != null) acknowledged = releaseAccepted(batch, applied);
                } finally {
                    complete.accept(acknowledged);
                }
            };
            if (batch != null && workerRelease(batch)) {
                try {
                    worker.execute(retire);
                    return;
                } catch (java.util.concurrent.RejectedExecutionException rejected) {
                    // Shutdown cannot abandon a lease.
                    try { failed(rejected); } finally { retire.run(); }
                    return;
                }
            }
            retire.run();
        }
        // A logical no-op ACK releases ownership but does not spend a physical Post slot.
        default boolean countsForPacing(T batch) { return true; }
        default long retryDelayNs(T batch) { return 0; }
        void due(long atNs);
        void failed(RuntimeException error);
        default void observed(T batch, Timing timing) { }
    }

    @FunctionalInterface interface Timer {
        Runnable schedule(long delayNs, Runnable wake);
    }

    static final long UNSET = Long.MIN_VALUE;
    private static final long MIN_PRIORITY_INTERVAL_NS = TimeUnit.MILLISECONDS.toNanos(100);
    private static final long MAX_PREPARATION_NS = TimeUnit.MILLISECONDS.toNanos(34);
    private static final long MAX_WORKER_LEAD_NS = TimeUnit.MILLISECONDS.toNanos(2);
    private static final long CONTINUATION_POLL_INITIAL_NS = TimeUnit.MICROSECONDS.toNanos(100);
    private static final long CONTINUATION_POLL_SECOND_NS = TimeUnit.MICROSECONDS.toNanos(150);
    private static final long CONTINUATION_POLL_NS = TimeUnit.MICROSECONDS.toNanos(250);
    private static final long CONTINUATION_LIMIT_NS = TimeUnit.MILLISECONDS.toNanos(250);
    private static final int MAX_CONTINUATION_STEPS = 8;

    record Timing(long available, long captureDue, long deadline, long capturedFrom, long capturedAt,
                  long enqueued, long appliedFrom, long appliedAt, long nextCaptureDue, long interval, long previousApply,
                  boolean priority, boolean applied) {
        long startDelay() { return capturedFrom == UNSET ? -1 : capturedFrom - captureDue; }
        long captureTime() { return capturedAt == UNSET ? -1 : capturedAt - capturedFrom; }
        long appliedInterval() { return applied && previousApply != UNSET ? appliedFrom - previousApply : -1; }
        long overrun() { return applied && !priority ? Math.max(0, appliedFrom - deadline) : -1; }
        long skippedSlots() { return Math.max(0, overrun()) / interval; }
    }

    private record Slot(long available, long captureDue, long deadline, long interval, long previousApply, boolean priority) { }

    /** Scheduler monitor owns retirement, pacing and the queued batch.
     * Timestamps are published across executor handoffs; the terminal timestamp also
     * claims completion exactly once, without a separate Flight monitor. */
    private static final class Flight<T> {
        final Slot slot;
        volatile long capturedFrom = UNSET, capturedAt = UNSET, enqueued = UNSET;
        volatile long appliedFrom = UNSET;
        private final AtomicLong appliedAt = new AtomicLong(UNSET);
        boolean retired;
        boolean resetPacing;
        boolean directWorker;
        T batch;

        Flight(Slot slot) { this.slot = slot; }

        boolean finishApply(long now) {
            return appliedAt.compareAndSet(UNSET, now);
        }

        // Called only by the owner completing the flight after release. The slot and
        // stage timestamps are final for this flight; duplicate callbacks cannot alter them.
        Timing timing(boolean applied, long nextCaptureDue) {
            return new Timing(slot.available(), slot.captureDue(), slot.deadline(), capturedFrom, capturedAt,
                    enqueued, appliedFrom, appliedAt.get(), nextCaptureDue, slot.interval(), slot.previousApply(), slot.priority(), applied);
        }
    }

    private final LongSupplier clock;
    private final Timer timer;
    private final Executor worker, ui;
    private final Target<T> target;
    private final CaptureDelivery captureDelivery = new CaptureDelivery();
    private final QueuedDelivery queuedDelivery = new QueuedDelivery();
    private boolean pending, priority, suspended, closed, uiWakeQueued;
    private int limit = 30;
    private long availableAt, wakeId, preparationNs, nextCaptureDue = UNSET;
    private long lastApplied = UNSET, lastPriority = UNSET, retryNotBefore = UNSET;
    private long workerLeadNs;
    private boolean smooth;
    private Runnable cancelWake;
    private Flight<T> active;

    PresentationScheduler(LongSupplier clock, Timer timer,
                          Executor worker, Executor ui, Target<T> target) {
        this.clock = clock;
        this.timer = timer;
        this.worker = worker;
        this.ui = ui;
        this.target = target;
    }

    synchronized void profile(io.github.externalvnc.common.RenderProfile profile) {
        smooth = profile == io.github.externalvnc.common.RenderProfile.SMOOTH;
        workerLeadNs = 0;
    }

    synchronized void request(boolean urgent) {
        if (closed) return;
        if (!pending) availableAt = clock.getAsLong();
        pending = true;
        priority |= urgent;
        if (urgent && active == null) cancelTimer();
        arm();
    }

    synchronized void wakePending() { arm(); }

    void limit(int fps) {
        Runnable discard;
        synchronized (this) {
            int next = Math.max(1, fps);
            if (limit == next || closed) return;
            limit = next;
            discard = invalidate(false);
        }
        if (discard != null) discard.run();
    }

    void suspend() { changeOutput(true, false); }

    synchronized void resume() {
        suspended = false;
        request(true);
    }

    void reset() { changeOutput(false, false); }

    void close() { changeOutput(true, true); }

    private void changeOutput(boolean pause, boolean closing) {
        Runnable discard;
        synchronized (this) {
            suspended |= pause;
            closed |= closing;
            discard = invalidate(true);
        }
        if (discard != null) discard.run();
    }

    // Called under the scheduler monitor. Release the detached lease outside it.
    private Runnable invalidate(boolean resetPacing) {
        cancelTimer();
        if (resetPacing) {
            lastApplied = UNSET;
            preparationNs = workerLeadNs = 0;
            retryNotBefore = UNSET;
        }
        var flight = active;
        T batch = null;
        if (flight != null) {
            flight.retired = true;
            flight.resetPacing |= resetPacing;
            if (!pending) availableAt = flight.slot.available();
            pending = !closed;
            batch = takeBatch(flight);
        }
        target.due(0);
        arm();
        T discarded = batch;
        return discarded == null ? null : () -> finish(flight, discarded, false);
    }

    private void arm() {
        if (closed || suspended || active != null || cancelWake != null || !pending || !target.ready()) return;
        long now = clock.getAsLong();
        long interval = interval();
        boolean urgent = priority && (lastPriority == UNSET || now - lastPriority >= MIN_PRIORITY_INTERVAL_NS);
        long deadline = urgent || lastApplied == UNSET ? now : Math.max(now, lastApplied + interval);
        long preparation = target.workerReady() ? Math.min(workerLeadNs, interval / 4)
                : Math.min(preparationNs, Math.min(interval, MAX_PREPARATION_NS));
        deadline = Math.max(deadline, retryNotBefore);
        long started = Math.max(Math.max(now, deadline - preparation), retryNotBefore);
        var slot = new Slot(availableAt, started, deadline, interval, lastApplied, urgent);
        long revision = ++wakeId;
        nextCaptureDue = started;
        target.due(deadline);
        cancelWake = timer.schedule(started - now, () -> wake(revision, slot));
    }

    private long interval() { return (1_000_000_000L + limit - 1) / limit; }

    private void cancelTimer() {
        wakeId++;
        if (cancelWake != null) cancelWake.run();
        cancelWake = null;
        nextCaptureDue = UNSET;
    }

    private void wake(long revision, Slot slot) {
        Flight<T> flight;
        synchronized (this) {
            if (revision != wakeId || closed || suspended) return;
            cancelWake = null;
            nextCaptureDue = UNSET;
            if (!target.ready()) {
                target.due(0);
                return;
            }
            active = flight = new Flight<>(slot);
            pending = priority = false;
            retryNotBefore = UNSET;
            if (slot.priority()) lastPriority = clock.getAsLong();
        }
        try {
            worker.execute(() -> captureDelivery.capture(flight));
        } catch (RuntimeException error) {
            target.failed(error);
            finish(flight, null, false);
        }
    }

    /** Owns the captured batch until transfer to UI delivery or synchronous retirement. */
    private final class CaptureDelivery {
        private void capture(Flight<T> flight) {
            T batch = null;
            try {
                if (ready(flight)) {
                    flight.capturedFrom = clock.getAsLong();
                    batch = target.capture();
                    flight.capturedAt = clock.getAsLong();
                }
            } catch (RuntimeException error) {
                flight.capturedAt = clock.getAsLong();
                try { target.failed(error); }
                finally { finish(flight, batch, false); }
                return;
            }
            deliverCaptured(flight, batch);
        }

        private void deliverCaptured(Flight<T> flight, T batch) {
            boolean direct;
            try {
                direct = batch != null && target.workerEligible(batch);
                if (direct && deferWorkerUntilDeadline(flight, batch)) return;
            } catch (RuntimeException error) {
                try { target.failed(error); }
                finally { finish(flight, batch, false); }
                return;
            }
            if (direct) {
                applyOnWorker(flight, batch);
                return;
            }
            try {
                if (batch != null && prepareDelivery(flight, batch)) return;
            } catch (RuntimeException error) {
                try { target.failed(error); }
                finally { finish(flight, batch, false); }
                return;
            }
            finish(flight, batch, false);
        }

        private void applyOnWorker(Flight<T> flight, T batch) {
            flight.directWorker = true;
            boolean applied = false;
            boolean continued = false;
            try {
                if (ready(flight)) {
                    flight.enqueued = clock.getAsLong();
                    target.queued(batch);
                    flight.appliedFrom = clock.getAsLong();
                    PresentationContinuation continuation = target.workerContinuation(batch);
                    if (continuation != null) {
                        var delivery = new ContinuedDelivery(flight, batch, continuation);
                        continued = true;
                        delivery.run();
                    } else {
                        applied = target.applyWorker(batch);
                    }
                }
            } catch (RuntimeException error) {
                target.failed(error);
            } finally {
                if (!continued) finishWorker(flight, batch, applied);
            }
        }

        private void finishWorker(Flight<T> flight, T batch, boolean applied) {
            finishWorker(flight, batch, applied, null);
        }

        private void finishWorker(Flight<T> flight, T batch, boolean applied, PresentationContinuation continuation) {
            if (!flight.finishApply(clock.getAsLong())) return;
            boolean acknowledged = false;
            try {
                acknowledged = target.releaseAccepted(batch, applied);
            } finally {
                try {
                    if (!acknowledged && continuation != null) cancelContinuation(flight, continuation);
                } finally {
                    observeCompletion(flight, batch, acknowledged);
                }
            }
        }
    }

    /** One detached batch, one continuation and at most one delayed wake. It is
     * deliberately not flight.batch: invalidation must not release a GPU Lease
     * before the owning worker has stopped using it. */
    private final class ContinuedDelivery {
        private final Flight<T> flight;
        private final T batch;
        private final PresentationContinuation continuation;
        private final AtomicLong wake = new AtomicLong();
        private int busyStreak;

        ContinuedDelivery(Flight<T> flight, T batch, PresentationContinuation continuation) {
            this.flight = flight;
            this.batch = batch;
            this.continuation = continuation;
        }

        private boolean live() {
            return ready(flight) && clock.getAsLong() - flight.appliedFrom < CONTINUATION_LIMIT_NS;
        }

        private PresentationContinuation.Step advanceBounded() {
            for (int step = 0; step < MAX_CONTINUATION_STEPS; step++) {
                if (!live()) return PresentationContinuation.Step.FAILED;
                var outcome = continuation.advance();
                if (outcome != PresentationContinuation.Step.PROGRESS) return outcome;
                busyStreak = 0;
            }
            return PresentationContinuation.Step.PROGRESS;
        }

        private long nextBusyPollNs() {
            int attempt = busyStreak++;
            if (attempt == 0) return CONTINUATION_POLL_INITIAL_NS;
            return attempt == 1 ? CONTINUATION_POLL_SECOND_NS : CONTINUATION_POLL_NS;
        }

        private void run() {
            PresentationContinuation.Step outcome;
            try {
                outcome = advanceBounded();
                if (outcome == PresentationContinuation.Step.PROGRESS || outcome == PresentationContinuation.Step.BUSY) {
                    delay(outcome == PresentationContinuation.Step.BUSY ? nextBusyPollNs() : 0);
                    return;
                }
            } catch (RuntimeException | LinkageError error) {
                stop(error);
                return;
            }
            if (outcome == PresentationContinuation.Step.APPLIED && live()) captureDelivery.finishWorker(flight, batch, true, continuation);
            else stop(null);
        }

        private void delay(long delayNs) {
            long ticket = wake.incrementAndGet();
            timer.schedule(delayNs, () -> dispatch(ticket));
        }

        private void dispatch(long ticket) {
            if (!wake.compareAndSet(ticket, ticket + 1)) return;
            try {
                worker.execute(this::run);
            } catch (java.util.concurrent.RejectedExecutionException rejected) {
                // No native pointer to the Lease survives a synchronous advance.
                // Quarantine the GPU producer without calling it off-owner.
                try {
                    continuation.abandon();
                    target.failed(rejected);
                } finally {
                    captureDelivery.finishWorker(flight, batch, false);
                }
            }
        }

        private void stop(Throwable error) {
            try {
                if (error == null) cancelContinuation(flight, continuation);
                else {
                    continuation.cancel();
                    target.failed(new IllegalStateException("Worker continuation failed", error));
                }
            } finally {
                captureDelivery.finishWorker(flight, batch, false);
            }
        }
    }

    private void cancelContinuation(Flight<T> flight, PresentationContinuation continuation) {
        if (ready(flight)) continuation.cancel();
        else continuation.invalidate();
    }

    /** Hold at most the one existing flight until its pacing deadline; never route an
     * early ordinary Native capture through UI merely because it finished early. */
    private boolean deferWorkerUntilDeadline(Flight<T> flight, T batch) {
        long delay = flight.slot.deadline() - clock.getAsLong();
        if (delay <= 0) return false;
        synchronized (this) {
            if (!ready(flight)) return false;
            delay = flight.slot.deadline() - clock.getAsLong();
            if (delay <= 0) return false;
            flight.batch = batch;
            try {
                cancelWake = timer.schedule(delay, () -> wakePreparedWorker(flight));
            } catch (RuntimeException error) {
                flight.batch = null;
                throw error;
            }
            return true;
        }
    }

    private void wakePreparedWorker(Flight<T> flight) {
        T batch;
        synchronized (this) {
            if (active != flight || flight.retired) return;
            cancelWake = null;
            batch = takeBatch(flight);
        }
        if (batch == null) return;
        try {
            worker.execute(() -> captureDelivery.deliverCaptured(flight, batch));
        } catch (RuntimeException error) {
            try { target.failed(error); }
            finally { finish(flight, batch, false); }
        }
    }

    private boolean prepareDelivery(Flight<T> flight, T batch) {
        synchronized (this) {
            if (!ready(flight)) return false;
            long observed = Math.min(MAX_PREPARATION_NS, flight.capturedAt - flight.slot.captureDue());
            preparationNs = Math.max(observed, (3 * preparationNs + observed) / 4);
            long delay = flight.slot.deadline() - clock.getAsLong();
            if (delay > 0) cancelWake = timer.schedule(delay, () -> queuedDelivery.enqueue(flight));
            flight.batch = batch;
            if (delay > 0) return true;
        }
        queuedDelivery.enqueue(flight);
        return true;
    }

    private synchronized T takeBatch(Flight<T> flight) {
        T batch = flight.batch;
        flight.batch = null;
        return batch;
    }

    /** UI handoff and completion own no independent lock: queued-flight state
     * remains protected by the outer scheduler monitor, exactly as on capture. */
    private final class QueuedDelivery {
        private void enqueue(Flight<T> flight) {
            boolean post;
            try {
                post = markQueued(flight);
            } catch (RuntimeException error) {
                rejectDelivery(flight, error);
                return;
            }
            if (!post) return;
            try {
                ui.execute(this::applyQueued);
            } catch (RuntimeException error) {
                rejectDelivery(consumeUiWake(), error);
            }
        }

        private boolean markQueued(Flight<T> flight) {
            synchronized (PresentationScheduler.this) {
                if (active != flight || flight.retired) return false;
                cancelWake = null;
                flight.enqueued = clock.getAsLong();
                target.queued(flight.batch);
                if (uiWakeQueued) return false;
                uiWakeQueued = true;
                return true;
            }
        }

        // A cancelled delivery leaves at most one runnable on a blocked UI queue.
        private Flight<T> consumeUiWake() {
            synchronized (PresentationScheduler.this) {
                uiWakeQueued = false;
                return active != null && active.enqueued != UNSET ? active : null;
            }
        }

        private void applyQueued() {
            var flight = consumeUiWake();
            if (flight != null) apply(flight);
        }

        private void rejectDelivery(Flight<T> flight, RuntimeException error) {
            target.failed(error);
            if (flight == null) return;
            T batch = takeBatch(flight);
            if (batch != null) finish(flight, batch, false);
        }

        private void apply(Flight<T> flight) {
            T batch = takeBatch(flight);
            if (batch == null) return;
            try {
                if (!ready(flight)) {
                    finishApply(flight, batch, false);
                    return;
                }
                flight.appliedFrom = clock.getAsLong();
                target.applyAsync(batch, worker, applied -> finishApply(flight, batch, applied));
            } catch (RuntimeException error) {
                target.failed(error);
                finishApply(flight, batch, false);
            }
        }

        private void finishApply(Flight<T> flight, T batch, boolean applied) {
            if (flight.finishApply(clock.getAsLong())) finish(flight, batch, applied);
        }
    }

    private synchronized boolean ready(Flight<T> flight) {
        return active == flight && !flight.retired && !closed && !suspended && target.ready();
    }

    private void finish(Flight<T> flight, T batch, boolean applied) {
        target.dispatchRelease(batch, worker, applied, acknowledged -> observeCompletion(flight, batch, acknowledged));
    }

    private void observeCompletion(Flight<T> flight, T batch, boolean acknowledged) {
        boolean paced = acknowledged && batch != null && target.countsForPacing(batch);
        long next = complete(flight, acknowledged, paced, batch == null ? 0 : target.retryDelayNs(batch));
        target.observed(batch, flight.timing(acknowledged, next));
    }

    private long captureLead(Flight<T> flight) {
        long capture = flight.capturedAt - flight.slot.captureDue();
        if (!smooth) return Math.max(0L, Math.min(MAX_WORKER_LEAD_NS, capture - 250_000L));
        // Absorb wake jitter only under sustained delivery pressure. arm() also
        // caps the lead at a quarter-period. Never advance the actual submit.
        long late = Math.max(0L, flight.appliedFrom - Math.max(flight.slot.deadline(), flight.capturedAt));
        long service = flight.appliedAt.get() - flight.appliedFrom;
        long pressure = Math.max(0L, service - flight.slot.interval() * 3 / 4);
        long allowance = Math.min(1_000_000L, late + pressure);
        return Math.min(4_000_000L, Math.max(0L, capture) + allowance);
    }

    private synchronized long complete(Flight<T> flight, boolean applied, boolean paced, long retryDelay) {
        if (active != flight) return UNSET;
        if (applied && !flight.resetPacing) {
            // Both synchronous and resumable flights are paced by admission.
            // active is retained until final ACK/release, so a long GPU flight
            // already consumes its interval; never add another full interval.
            if (paced) lastApplied = flight.appliedFrom;
            if (flight.directWorker) {
                // Include timer dispatch and worker queue, not only capture service time.
                // Bounded lead retains strict apply spacing and exactly one lease.
                long observed = captureLead(flight);
                // Fast attack, slow decay avoids oscillating after a single
                // fast capture between two delayed dispatches.
                workerLeadNs = Math.max(observed, (3 * workerLeadNs + observed) / 4);
            }
        }
        if (!applied && retryDelay > 0 && !flight.retired && !closed && !suspended) {
            long now = clock.getAsLong();
            if (!pending) availableAt = now;
            pending = true;
            retryNotBefore = now + retryDelay;
        }
        active = null;
        target.due(0);
        arm();
        return nextCaptureDue;
    }
}
