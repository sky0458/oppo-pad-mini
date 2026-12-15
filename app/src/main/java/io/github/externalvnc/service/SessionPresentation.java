package io.github.externalvnc.service;

import io.github.externalvnc.common.FrameDelivery;
import io.github.externalvnc.common.FrameDelivery.PresentationRoute;
import io.github.externalvnc.common.FramePipelineProgress;
import io.github.externalvnc.common.FrameMetadata;
import io.github.externalvnc.common.FrameRegion;
import io.github.externalvnc.common.OperationIdentity;
import io.github.externalvnc.common.PresentationContinuation;
import io.github.externalvnc.common.PresentOutcome;
import io.github.externalvnc.common.SessionMetrics;
import io.github.externalvnc.domain.RemoteSession;
import io.github.externalvnc.service.SessionService.Frame;
import java.util.List;
import java.util.concurrent.Executor;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.ObjLongConsumer;
import java.util.function.LongSupplier;
import java.util.function.Predicate;
import java.util.function.Supplier;

/** Delivers leased pixels to the output that requested them, within the active transport epoch. */
final class SessionPresentation implements PresentationScheduler.Target<SessionPresentation.Batch> {
    record Output(FrameDeliveryCoordinator delivery, long revision, long generation) { }
    static final class Batch {
        final Output output;
        final FrameDelivery capture;
        final Frame frame;
        long enqueuedAt;
        boolean workerOwned, gpuWorker;
        PresentationRoute ordinaryUiRoute = PresentationRoute.UI_ORDINARY;
        long workerStartedAt;
        NativePostResult preparedPost;
        PresentOutcome outcome = PresentOutcome.STALE;
        long workerDuration, workerPostReturnedAt, retryDelayNs, sampledCpuNs = -1;

        Batch(Output output, FrameDelivery capture, Frame frame) {
            this.output = output;
            this.capture = capture;
            this.frame = frame;
        }

        String gpuTrace() {
            return gpuWorker ? " backend=VULKAN outcome=" + outcome.state() + " uploadBytes=" + outcome.bytes()
                    + " logicalSubmitNs=" + workerDuration : "";
        }

        void prepared(NativePostResult result) {
            preparedPost = result;
            outcome = result.outcome();
            if (result.gpu() != null) {
                gpuWorker = true;
                workerDuration = result.gpu().durationNs();
            }
        }

        boolean countsForPacing() { return outcome.changed(); }
    }

    record Trace(BooleanSupplier enabled, ObjLongConsumer<String> log, PresenterCpuSampler cpu) {
        Trace(BooleanSupplier enabled, ObjLongConsumer<String> log) {
            this(enabled, log, new PresenterCpuSampler(() -> -1, (message, generation) -> { }));
        }
    }

    private ForegroundOutputProof foregroundProof = ForegroundOutputProof.NONE;

    void observeForegroundProofs(SessionRetrySchedule retries, BooleanSupplier visible) {
        foregroundProof = new ForegroundOutputProof(retries, visible, output, frameSync, identity);
    }

    private final PresentationScheduler<Batch> scheduler;
    private final LongSupplier clock;
    private final RemoteSession session;
    private final FrameSyncCoordinator frameSync;
    private final SessionMetrics metrics;
    private final FramePipelineProgress pipeline;
    private final OperationIdentity.SessionIdentity identity;
    private final Supplier<Output> output;
    private final Predicate<Frame> accepts;
    private final Consumer<RuntimeException> failure;
    private final FrameSnapshotCoordinator snapshots;
    private final FrameRecoveryController recovery;
    private final ObjLongConsumer<Frame> onSync;
    private final Trace trace;
    private final AtomicInteger traceRemaining = new AtomicInteger(256);
    private final AtomicReference<Batch> pendingSpecial = new AtomicReference<>();
    private final NativeRetirement nativeRetirement = new NativeRetirement();
    private final NativeWorkerDelivery nativeWorker = new NativeWorkerDelivery();

    SessionPresentation(LongSupplier clock, PresentationScheduler.Timer timer, Executor worker, Executor ui,
                        RemoteSession session, FrameSyncCoordinator frameSync, SessionMetrics metrics,
                        FramePipelineProgress pipeline, OperationIdentity.SessionIdentity identity, Supplier<Output> output,
                        FrameSnapshotCoordinator snapshots, FrameRecoveryController recovery, ObjLongConsumer<Frame> onSync,
                        Predicate<Frame> accepts, Consumer<RuntimeException> failure, Trace trace) {
        this.clock = clock;
        this.session = session;
        this.frameSync = frameSync;
        this.metrics = metrics;
        this.pipeline = pipeline;
        this.identity = identity;
        this.output = output;
        this.accepts = accepts;
        this.failure = failure;
        this.snapshots = snapshots;
        this.recovery = recovery;
        this.onSync = onSync;
        this.trace = trace;
        scheduler = new PresentationScheduler<>(clock, timer, worker, ui, this);
    }

    void configure(io.github.externalvnc.common.RenderProfile profile, int fps) {
        metrics.timings().renderProfile(profile);
        scheduler.profile(profile);
        limit(fps);
    }

    void request(boolean priority) { scheduler.request(priority); }
    void limit(int fps) {
        metrics.timings().presentationTarget(fps);
        scheduler.limit(fps);
    }
    void resourceLimit(int fps) {
        metrics.timings().presentationTarget(fps);
        scheduler.limitAfterFlight(fps);
    }

    void suspend() { scheduler.suspend(); }
    void generationChanged() { scheduler.reset(); }

    void visibility(boolean visible) {
        suspend();
        if (visible) scheduler.resume();
    }
    void close() { scheduler.close(); }

    FrameMetadata legacyMetadata(long generation, long sequence, int width, int height, List<FrameRegion> regions) {
        long now = clock.getAsLong();
        long pixelChangeNs = pipeline.snapshot(now).lastActualPixelChangeNs();
        boolean full = FrameDeliveryCoordinator.isFullScreenRegions(regions, width, height);
        return FrameMetadata.trusted(identity.transportEpoch(), generation, sequence, pixelChangeNs > 0 ? pixelChangeNs : now,
                now, full, false, true, 0);
    }

    boolean recordLegacy(FrameMetadata meta, Predicate<OperationIdentity> liveRecovery) {
        if (meta == null || meta.framebufferTainted()) return false;
        if (meta.snapshotIdentity() != null && !liveRecovery.test(meta.snapshotIdentity())) return false;
        pipeline.recordValidatedFramePublished(meta.frameGeneration(), meta.frameSequence(),
                meta.framebufferCompleteTrusted(), clock.getAsLong());
        return true;
    }

    void onApplied(Frame frame, long durationNs) {
        long now = clock.getAsLong();
        metrics.applied(durationNs);
        pipeline.recordFrameApplied(frame.generation, frame.sequence, now);
        boolean baseline = frame.completeBaseline || frame.pixels != null;
        if (baseline) {
            snapshots.markDelivered(frame.epoch, frame.generation, frame.snapshotIdentity);
            session.resolutionFrameApplied(frame.generation, frame.width, frame.height);
        }
        if (frameSync.onFrameApplied(frame.generation, frame.sequence, baseline, now)) {
            session.synchronizedFrame(true);
            onSync.accept(frame, now);
        }
        boolean visible = frame.nativeDelivery == null || !frame.nativeDelivery.noVisibleChange();
        long pixelChange = visible && frame.pixelUpdateObserved ? frame.decodedAtNs : 0;
        recovery.onOutputApplied(frame.epoch, frame.generation, pipeline.outputGeneration(),
                frame.sequence, baseline, pixelChange, now);
        session.notifyFrameAppliedForEncodingSwitch(frame.encodingObservationGeneration, frame.generation, frame.sequence);
        if (frame.nativeDelivery != null && !visible)
            onNativeUnchanged(frame);
    }

    void onDrawn(long generation, long outputRevision, long sequence, long drawNs, long decodedAtNs) {
        long now = clock.getAsLong();
        foregroundProof.drawn(generation, outputRevision, sequence, now);
        if (!frameSync.onFrameDrawn(sequence, now)) return;
        metrics.drawn(generation, sequence);
        metrics.timings().recordStage(SessionMetrics.Stage.DRAW, drawNs);
        if (decodedAtNs > 0) metrics.timings().recordStage(SessionMetrics.Stage.DECODE_TO_DRAW, now - decodedAtNs);
        pipeline.recordFrameDrawn(generation, sequence, now);
        recovery.onFrameDrawn(identity.transportEpoch(), generation, outputRevision, sequence, now);
        if (takeTrace()) trace.log().accept("sequence=" + sequence + " output=" + outputRevision
                + " drawAtNs=" + now + " drawDurationNs=" + drawNs + " decodedAtNs=" + decodedAtNs, generation);
    }

    /** A crop-external update changed no displayed pixel. Retire logical progress
     * without incrementing physical draw FPS or recording decode-to-draw latency. */
    private void onNativeUnchanged(Frame frame) {
        long now = clock.getAsLong();
        if (!frameSync.onFrameDrawn(frame.sequence, now)) return;
        pipeline.recordFrameDrawn(frame.generation, frame.sequence, now);
    }

    @Override public boolean ready() {
        Output binding = output.get();
        Batch pending = pendingSpecial.get();
        return binding != null && (pending == null || !pending.output.equals(binding));
    }

    @Override public Batch capture() {
        Output binding = output.get();
        if (binding == null) return null;
        long generation = binding.generation();
        FrameDelivery capture = session.captureDelivery(identity, generation, binding.revision(), frameSync.needsBaseline(generation));
        if (capture == null) return null;
        try {
            return new Batch(binding, capture, binding.delivery().prepare(identity.transportEpoch(), capture));
        } catch (RuntimeException | Error error) {
            capture.finish(false);
            throw error;
        }
    }

    @Override public void queued(Batch batch) {
        Frame frame = batch.frame;
        batch.enqueuedAt = clock.getAsLong();
        pipeline.recordFrameEnqueued(frame.generation, frame.sequence, 1, batch.enqueuedAt, batch.enqueuedAt);
        metrics.renderQueue(1, batch.enqueuedAt);
    }

    @Override public boolean apply(Batch batch) {
        Frame frame = batch.frame;
        if (!valid(batch)) return false;
        metrics.timings().recordStage(SessionMetrics.Stage.UI_QUEUE, clock.getAsLong() - batch.enqueuedAt);
        boolean applied = batch.output.delivery().apply(frame);
        if (!applied || !valid(batch)) return false;
        batch.outcome = PresentOutcome.draw(0);
        return true;
    }

    @Override public void applyAsync(Batch batch, Executor worker, Consumer<Boolean> done) {
        Frame frame = batch.frame;
        if (frame.nativeDelivery == null) {
            done.accept(apply(batch));
            return;
        }
        if (!valid(batch)) {
            done.accept(false);
            return;
        }
        metrics.timings().recordStage(SessionMetrics.Stage.UI_QUEUE, clock.getAsLong() - batch.enqueuedAt);
        batch.capture.recordPresentationRoute(ordinary(frame) ? batch.ordinaryUiRoute : PresentationRoute.UI_SPECIAL);
        if (batch.output.delivery().nativeOutput.prepareNative(frame, batch.output.revision(), worker, () -> valid(batch),
                result -> preparedResult(batch, result, done))) return;
        batch.output.delivery().applyAsync(frame, worker, () -> batch.output.equals(output.get()),
                applied -> {
                    boolean current = applied && valid(batch);
                    if (current) batch.outcome = PresentOutcome.draw(0);
                    done.accept(current);
                });
    }

    private void preparedResult(Batch batch, NativePostResult result, Consumer<Boolean> done) {
        batch.prepared(result);
        batch.workerPostReturnedAt = clock.getAsLong();
        done.accept(result.outcome().accepted() && valid(batch));
    }

    private boolean valid(Batch batch) {
        return batch.output.equals(output.get()) && accepts.test(batch.frame);
    }

    @Override public boolean workerReady() {
        Output binding = output.get();
        return binding != null && !frameSync.needsBaseline(binding.generation())
                && binding.delivery().nativeOutput.workerReady(binding.revision());
    }

    @Override public boolean workerEligible(Batch batch) {
        Frame frame = batch.frame;
        if (frame.nativeDelivery == null || !ordinary(frame)) return false;
        // Preserve the scheduler's decision. The binding may already have
        // changed by the time the UI dequeues the preparation request.
        if (frameSync.needsBaseline(frame.generation)) {
            batch.ordinaryUiRoute = PresentationRoute.UI_BASELINE_PENDING;
            return false;
        }
        if (!batch.output.delivery().nativeOutput.workerReady(batch.output.revision())) {
            batch.ordinaryUiRoute = PresentationRoute.UI_OUTPUT_UNBOUND;
            return false;
        }
        return true;
    }

    private static boolean ordinary(Frame frame) {
        return !frame.completeBaseline && frame.snapshotIdentity == null && frame.encodingObservationGeneration == 0;
    }

    @Override public boolean applyWorker(Batch batch) { return nativeWorker.postCpu(batch); }

    @Override public PresentationContinuation workerContinuation(Batch batch) {
        return nativeWorker.continueGpu(batch);
    }

    /** CPU same-call telemetry stays distinct from asynchronous GPU logical submission. */
    private final class NativeWorkerDelivery {
        private boolean postCpu(Batch batch) {
            batch.workerOwned = true;
            if (!valid(batch)) return false;
            batch.capture.recordPresentationRoute(PresentationRoute.WORKER);
            long started = clock.getAsLong();
            long cpuStart = trace.cpu().begin(started);
            long posted = batch.output.delivery().nativeOutput.postWorker(batch.frame, batch.output.revision(), () -> valid(batch));
            batch.outcome = PresentOutcome.nativeWindow(posted);
            batch.workerPostReturnedAt = clock.getAsLong();
            batch.workerDuration = batch.workerPostReturnedAt - started;
            batch.sampledCpuNs = trace.cpu().measure(cpuStart, batch.workerDuration, posted);
            return batch.outcome.accepted() && valid(batch);
        }

        private PresentationContinuation continueGpu(Batch batch) {
            NativeOutputDelivery route = batch.output.delivery().nativeOutput;
            long revision = batch.output.revision();
            // No GPU callback or capturing lambda on the disabled CPU route.
            if (!route.continuationReady(revision) || !valid(batch) || !ordinary(batch.frame)) return null;
            long started = clock.getAsLong();
            PresentationContinuation continuation = route.continueWorker(batch.frame, revision, () -> valid(batch));
            if (continuation == null) return null;
            batch.workerOwned = batch.gpuWorker = true;
            batch.workerStartedAt = started;
            try {
                batch.capture.recordPresentationRoute(PresentationRoute.WORKER);
            } catch (RuntimeException | LinkageError error) {
                continuation.cancel();
                throw error;
            }
            return continuation;
        }

        private boolean publishProgress(Batch batch) {
            Frame frame = batch.frame;
            long now = clock.getAsLong();
            if (!valid(batch) || !pipeline.recordNativePost(frame.generation, batch.output.revision(), frame.sequence, now,
                    frame.decodedAtNs, batch.workerPostReturnedAt, batch.outcome)) return false;
            metrics.applied(batch.workerDuration);
            if (batch.outcome.changed()) {
                metrics.drawn(frame.generation, frame.sequence); // Legacy draw counter means Native logical submission, not compositor display.
                metrics.timings().recordStage(SessionMetrics.Stage.DRAW, batch.workerDuration);
                if (frame.decodedAtNs > 0) metrics.timings().recordStage(SessionMetrics.Stage.DECODE_TO_DRAW, now - frame.decodedAtNs);
            }
            Output binding = batch.output;
            binding.delivery().nativeOutput.publishWorkerStatus(frame, binding.revision(), now,
                    status -> binding.equals(output.get()) && accepts.test(status.frame())
                            && onWorkerStatus(status.frame(), status.revision(), status.atNs(), status.pixelChangeNs()));
            return true;
        }

    }

    @Override public boolean countsForPacing(Batch batch) { return batch.countsForPacing(); }

    @Override public boolean workerRelease(Batch batch) { return batch.frame.nativeDelivery != null; }

    @Override public void release(Batch batch, boolean applied) { releaseAccepted(batch, applied); }

    @Override public boolean releaseAccepted(Batch batch, boolean applied) {
        metrics.renderQueue(0, 0);
        pipeline.recordRenderQueueState(0, 0);
        return nativeRetirement.release(batch, applied);
    }

    /** Lease retirement, bounded retry and special status publication form one
     * terminal ownership operation. The scheduler still advances only on ACK. */
    private final class NativeRetirement {
        private final NativePostRetry nativeRetry = new NativePostRetry();

        private boolean release(Batch batch, boolean applied) {
            // The binding may change after UI acknowledgement but before worker release.
            boolean accepted = applied && (!workerRelease(batch) || valid(batch));
            boolean acknowledged = finishProof(batch, accepted);
            if (batch.preparedPost != null) return publishPrepared(batch, acknowledged);
            if (!batch.workerOwned) return acknowledged;
            if (acknowledged) {
                resetNativeRetry(batch);
                return nativeWorker.publishProgress(batch);
            }
            if (batch.outcome.state() == PresentOutcome.State.RETRY && valid(batch)) {
                if (scheduleNativeRetry(batch) < 0) failed(new IllegalStateException("NativeWindow retry budget exhausted"));
            }
            return false;
        }

        /** Both cold and steady routes validate the same renderer outcome before the only lease ACK. */
        private boolean finishProof(Batch batch, boolean current) {
            boolean acceptProof = false;
            boolean acknowledged = false;
            NativePostResult prepared = batch.preparedPost;
            try {
                if (batch.gpuWorker) verifyGpu(batch, prepared);
                acceptProof = current && batch.outcome.accepted() && (prepared == null || prepared.status() != null);
            } finally {
                try {
                    acknowledged = batch.capture.finishAcknowledged(acceptProof);
                } finally {
                    if (!acknowledged && batch.outcome.accepted()) batch.outcome = PresentOutcome.STALE;
                    if (!acknowledged && prepared != null && prepared.gpu() != null) prepared.gpu().rejected().run();
                }
            }
            return acknowledged;
        }

        private void verifyGpu(Batch batch, NativePostResult prepared) {
            batch.workerPostReturnedAt = clock.getAsLong();
            PresentOutcome proof = batch.capture.gpuOutcome();
            if (prepared == null) {
                batch.workerDuration = Math.max(0, batch.workerPostReturnedAt - batch.workerStartedAt);
                batch.outcome = proof;
            } else if (!proof.equals(batch.outcome) && batch.outcome.accepted()) {
                batch.outcome = PresentOutcome.STALE;
            }
        }

        private boolean publishPrepared(Batch batch, boolean acknowledged) {
            NativePostResult result = batch.preparedPost;
            if (result.status() == null || !valid(batch)) return false;
            if (!acknowledged && result.outcome().accepted()) return false;
            if (acknowledged) {
                resetNativeRetry(batch);
                recordPreparedProgress(batch);
            } else if (result.outcome().state() == PresentOutcome.State.RETRY && scheduleNativeRetry(batch) >= 0) return false;
            pendingSpecial.set(batch);
            batch.output.delivery().nativeOutput.dispatchSpecialStatus(() -> {
                if (valid(batch)) result.status().run();
            }, () -> {
                if (pendingSpecial.compareAndSet(batch, null)) resumeAfterSpecial(acknowledged);
            });
            return acknowledged;
        }

        private void recordPreparedProgress(Batch batch) {
            // Cold special baselines are not input-feedback samples. An ordinary
            // frame prepared solely for unbound output uses the normal proxy.
            Frame frame = batch.frame;
            if (ordinary(frame)) pipeline.recordNativePost(frame.generation, batch.output.revision(),
                    frame.sequence, clock.getAsLong(), frame.decodedAtNs, batch.workerPostReturnedAt, batch.outcome);
        }

        private void resumeAfterSpecial(boolean acknowledged) {
            if (acknowledged) scheduler.request(false);
            else scheduler.wakePending();
        }

        private void resetNativeRetry(Batch batch) {
            nativeRetry.acknowledged(batch.output.generation(), batch.output.revision());
        }

        private long scheduleNativeRetry(Batch batch) {
            long decision = nativeRetry.rejected(batch.output.generation(), batch.output.revision());
            batch.retryDelayNs = Math.max(0, decision);
            return decision;
        }
    }

    @Override public long retryDelayNs(Batch batch) { return batch.retryDelayNs; }

    /** Coalesced UI-only state, not a lease acknowledgement or a pacing prerequisite. */
    boolean onWorkerStatus(Frame frame, long revision, long now, long pixelChangeNs) {
        if (frameSync.needsBaseline(frame.generation) || frame.sequence <= frameSync.appliedSequence()) return false;
        frameSync.onFrameApplied(frame.generation, frame.sequence, false, now);
        frameSync.onFrameDrawn(frame.sequence, now);
        recovery.onOutputApplied(frame.epoch, frame.generation, revision, frame.sequence, false, pixelChangeNs, now);
        if (pixelChangeNs > 0) {
            recovery.onFrameDrawn(frame.epoch, frame.generation, revision, frame.sequence, now);
            foregroundProof.drawn(frame.generation, revision, frame.sequence, now);
        }
        return true;
    }

    @Override public void observed(Batch batch, PresentationScheduler.Timing timing) {
        if (batch != null && batch.workerOwned) {
            batch.capture.recordWorkerQueue(timing.startDelay());
            trace.cpu().publish(batch.sampledCpuNs, batch.workerPostReturnedAt, batch.workerDuration,
                    batch.frame.generation, batch.output.revision());
        }
        metrics.timings().presentationAttempt(batch != null, timing.startDelay(), timing.captureTime(),
                timing.appliedInterval(), timing.overrun(), timing.skippedSlots());
        if (!takeTrace()) return;
        long generation = batch != null ? batch.frame.generation : pipeline.snapshot().generation();
        String frame = batch == null ? "sequence=0" : "sequence=" + batch.frame.sequence
                + " output=" + batch.output.revision() + " decodedAtNs=" + batch.frame.decodedAtNs + batch.gpuTrace();
        trace.log().accept(frame + " " + timing, generation);
    }

    private boolean takeTrace() {
        if (!trace.enabled().getAsBoolean() || traceRemaining.get() <= 0) return false;
        return traceRemaining.getAndDecrement() > 0;
    }

    @Override public void due(long atNs) { pipeline.recordPresentationDue(atNs); }
    @Override public void failed(RuntimeException error) { failure.accept(error); }
}
