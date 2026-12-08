package io.github.externalvnc.repo.manager.rfb;

import io.github.externalvnc.common.DesktopEvents;
import io.github.externalvnc.common.BusinessException;
import io.github.externalvnc.common.FrameCapture;
import io.github.externalvnc.common.FrameMetadata;
import io.github.externalvnc.common.FramePipelineProgress;
import io.github.externalvnc.common.FrameRegion;
import io.github.externalvnc.common.OperationIdentity;
import io.github.externalvnc.common.PixelCopyStats.Cause;
import io.github.externalvnc.common.SessionMetrics;
import io.github.externalvnc.repo.manager.rfb.codec.DecodeResult;
import io.github.externalvnc.repo.manager.rfb.codec.DecodeException;
import java.io.InterruptedIOException;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.LongPredicate;

/** Owns trusted pixel publication and explicit local snapshots within one RFB transport. */
final class FramebufferPresentation {
    record SnapshotRequest(long generation, OperationIdentity identity) {
        boolean matches(long current) { return generation <= 0 || generation == current; }

        static boolean matches(SnapshotRequest request, FramebufferState framebuffer) {
            return request != null && request.matches(framebuffer.generation());
        }

        boolean publishable(BooleanSupplier available, FramebufferState framebuffer) {
            return available.getAsBoolean() && matches(framebuffer.generation());
        }

        static SnapshotRequest newest(SnapshotRequest previous, SnapshotRequest next) {
            if (previous == null || previous.identity() == null) return next;
            if (next.identity() == null || next.identity().operationToken() < previous.identity().operationToken()) return previous;
            return next;
        }
    }
    record Layout(FramebufferState.Surface surface, FramebufferDamage.Layout damage) {
        static Layout prepare(int width, int height, FramebufferDamage damage, SessionMetrics.FrameTimings timings)
                throws InterruptedIOException {
            int pixels;
            try {
                pixels = FramebufferState.checkedPixels(width, height);
            } catch (DecodeException invalid) {
                throw new BusinessException(BusinessException.Code.PROTOCOL_ERROR, invalid);
            }
            if (damage != null) damage.reserveGeometry((long) pixels * Integer.BYTES, timings);
            try {
                return new Layout(FramebufferState.allocate(width, height, pixels),
                        damage == null ? null : new FramebufferDamage.Layout(width, height));
            } catch (OutOfMemoryError exhausted) {
                if (damage != null) damage.cancelGeometry();
                throw new BusinessException(BusinessException.Code.FRAMEBUFFER_MEMORY_LIMIT, exhausted);
            }
        }

        long install(FramebufferState framebuffer, FramebufferDamage accumulator) throws InterruptedIOException {
            if (accumulator == null) return framebuffer.install(surface);
            synchronized (accumulator) {
                if (accumulator.closed()) throw PixelResourceHandoff.retired();
                long generation = framebuffer.install(surface);
                accumulator.reset(generation, damage);
                return generation;
            }
        }
    }

    private final FramebufferState framebuffer;
    private final PixelResourceHandoff handoff;
    private volatile boolean closed;
    private final DesktopEvents listener;
    private final FramePipelineProgress pipeline;
    private final SessionMetrics metrics;
    private final BooleanSupplier available;
    private final FramebufferDamage damage;
    private final LegacyFramebufferDelivery legacy;
    private final LongPredicate codecScratchReservation;
    private final CaptureRetry retry;
    private final AtomicReference<SnapshotRequest> pendingLocalSnapshot = new AtomicReference<>();
    // Protected by the framebuffer lock along with canonical pixel data.
    private FrameMetadata committedFrame;
    private long lastCapturedSequence;
    private final Baseline lastBaseline = new Baseline();

    private static final class Baseline {
        private long generation, output;

        Cause cause(long expectedGeneration, long expectedOutput, boolean required, boolean snapshot) {
            if (snapshot) return Cause.RECOVERY_SNAPSHOT;
            if (!required) return null;
            return generation == expectedGeneration && output != expectedOutput ? Cause.OUTPUT_REBIND : Cause.INITIAL_BASELINE;
        }

        void captured(long nextGeneration, long nextOutput) {
            generation = nextGeneration;
            output = nextOutput;
        }
    }

    FramebufferPresentation(FramebufferState framebuffer, DesktopEvents listener, FramePipelineProgress pipeline,
                            SessionMetrics metrics, BooleanSupplier available) {
        this(framebuffer, listener, pipeline, metrics, available, ignored -> { });
    }

    FramebufferPresentation(FramebufferState framebuffer, DesktopEvents listener, FramePipelineProgress pipeline,
                            SessionMetrics metrics, BooleanSupplier available, Consumer<Runnable> delayRetry) {
        this(framebuffer, listener, pipeline, metrics, available, delayRetry, new PixelResourceHandoff());
    }

    FramebufferPresentation(FramebufferState framebuffer, DesktopEvents listener, FramePipelineProgress pipeline,
                            SessionMetrics metrics, BooleanSupplier available, Consumer<Runnable> delayRetry,
                            PixelResourceHandoff handoff) {
        this.framebuffer = framebuffer;
        this.handoff = handoff;
        this.listener = listener;
        this.pipeline = pipeline;
        this.metrics = metrics;
        this.available = available;
        retry = new CaptureRetry(delayRetry, available, pipeline::nowNs, metrics.timings(),
                () -> notifyPendingFrame(framebuffer.generation()));
        damage = listener.usesFrameCapture() ? new FramebufferDamage(Runtime.getRuntime().maxMemory(), handoff) : null;
        if (damage == null) {
            legacy = new LegacyFramebufferDelivery(framebuffer, listener, pipeline);
            codecScratchReservation = bytes -> false;
        } else {
            legacy = null;
            codecScratchReservation = bytes -> damage.reserveCodecScratch(bytes, metrics.timings());
        }
    }

    boolean requestSnapshot(long generation, OperationIdentity identity) {
        SnapshotRequest request = new SnapshotRequest(generation, identity);
        if (!request.publishable(available, framebuffer)) return false;
        if (deferred()) {
            if (!deferSnapshot(request)) return false;
            listener.onFrameAvailable(framebuffer.generation(), true);
            return true;
        }
        return legacy.request(request, () -> request.publishable(available, framebuffer), () -> deferSnapshot(request));
    }

    private boolean deferSnapshot(SnapshotRequest request) {
        if (!request.publishable(available, framebuffer)) return false;
        pendingLocalSnapshot.accumulateAndGet(request, SnapshotRequest::newest);
        return true;
    }

    boolean deferred() { return damage != null; }

    FrameCapture capture(long generation, boolean baseline) {
        if (damage == null || !available.getAsBoolean()) return null;
        var attempt = new FramebufferCaptureLock(framebuffer, retry, metrics.timings());
        FramebufferDamage.Lease lease = null;
        FrameCapture capture = null;
        try {
            if (!attempt.acquire() || !canCapture(generation)) return null;
            SnapshotRequest snapshot = pendingLocalSnapshot.get();
            boolean rebuilding = SnapshotRequest.matches(snapshot, framebuffer);
            long output = pipeline.outputGeneration();
            Cause reason = lastBaseline.cause(generation, output, baseline, rebuilding);
            lease = damage.reserve(generation, reason != null, rebuilding);
            if (lease == null) return null;
            var dense = reason == null ? damage.prepareDense(lease, metrics.timings()) : null;
            if (dense != null) capture = copyCommitted(lease, dense, baseline, output, null);
            else {
                attempt.unlock();
                capture = captureLatest(lease, attempt, reason, baseline, output, rebuilding ? snapshot : null);
            }
            return capture;
        } finally {
            attempt.unlock();
            if (lease != null && capture == null) damage.release(lease, false, metrics.timings(),
                    attempt.deferred() ? null : () -> notifyPendingFrame(framebuffer.generation()));
            attempt.close();
        }
    }

    private FrameCapture captureLatest(FramebufferDamage.Lease lease, FramebufferCaptureLock attempt, Cause reason,
                                       boolean baseline, long output, SnapshotRequest snapshot) {
        // Two optimistic plans, then one admitted full snapshot if new geometry-compatible writes keep arriving.
        for (int pass = 0; ; pass++) {
            Cause full = pass >= 2 ? Cause.CONCURRENT_DAMAGE_FALLBACK : reason;
            var plan = lease.plan(full, metrics.timings());
            if (!prepare(lease, plan, attempt)) return null;
            if (!attempt.acquire() || !canCapture(lease.generation) || pipeline.outputGeneration() != output) return null;
            var merge = damage.mergeCommitted(lease, plan);
            if (merge == FramebufferDamage.Merge.RETIRED) return null;
            if (merge == FramebufferDamage.Merge.COVERED)
                return copyCommitted(lease, plan, baseline, output, snapshot);
            var extended = damage.extendPrepared(lease, plan, metrics.timings());
            if (extended != null) return copyCommitted(lease, extended, baseline, output, snapshot);
            metrics.timings().captureReplanned();
            attempt.unlock();
        }
    }

    private boolean prepare(FramebufferDamage.Lease lease, PatchPlanner.Plan plan, FramebufferCaptureLock attempt) {
        if (damage.prepare(lease, plan, metrics.timings())) return true;
        if (damage.current(lease)) attempt.budgetDeferred();
        return false;
    }

    private FrameCapture copyCommitted(FramebufferDamage.Lease lease, PatchPlanner.Plan plan, boolean baseline,
                                       long output, SnapshotRequest snapshot) {
        long now = pipeline.nowNs();
        long sequence = snapshot != null || committedFrame.frameSequence() <= lastCapturedSequence
                ? framebuffer.nextSequence() : committedFrame.frameSequence();
        FrameMetadata meta = snapshot == null
                ? committedFrame.publishedAt(sequence, now)
                : FrameMetadata.trusted(0, lease.generation, sequence, 0, now, true, false, false, 0)
                        .forSnapshot(snapshot.identity());
        FrameCapture capture = damage.copy(framebuffer, meta, lease, plan, metrics.timings(),
                () -> notifyPendingFrame(framebuffer.generation()));
        synchronized (damage) {
            if (!damage.current(lease) || !available.getAsBoolean() || pipeline.outputGeneration() != output) return null;
            captured(meta, baseline, output, snapshot);
            return capture;
        }
    }

    private boolean canCapture(long generation) {
        return available.getAsBoolean() && generation == framebuffer.generation()
                && framebuffer.isComplete() && committedFrame != null;
    }

    private void captured(FrameMetadata meta, boolean baseline, long output, SnapshotRequest snapshot) {
        long generation = meta.frameGeneration();
        lastCapturedSequence = meta.frameSequence();
        retry.delivered();
        if (baseline) lastBaseline.captured(generation, output);
        if (snapshot != null) pendingLocalSnapshot.compareAndSet(snapshot, null);
        pipeline.recordValidatedFramePublished(generation, meta.frameSequence(), true, meta.publishedAtNs());
        pipeline.recordPendingPixels(generation, damage.pendingPixels(), damage.pendingSince());
        metrics.timings().framePublished();
    }

    private void notifyPendingFrame(long generation) {
        if (available.getAsBoolean() && generation == framebuffer.generation()) {
            retry.woke();
            pipeline.recordPendingPixels(generation, damage.pendingPixels(), damage.pendingSince());
            listener.onFrameAvailable(generation, false);
        }
    }

    boolean commit(FrameMetadata meta, List<FrameRegion> patches, int[] pixels) {
        long started = System.nanoTime();
        metrics.timings().frameCommitted();
        long generation = meta.frameGeneration();
        long sequence = meta.frameSequence();
        long now = meta.publishedAtNs();
        if (deferred()) {
            synchronized (damage) {
                if (damage.closed()) return false;
                boolean first = committedFrame == null;
                committedFrame = meta;
                pipeline.recordTrustedFrameDecoded(generation, sequence, true, now);
                pipeline.recordPendingPixels(generation, damage.pendingPixels(), damage.pendingSince());
                metrics.timings().recordStage(SessionMetrics.Stage.PIXEL_COMMIT, System.nanoTime() - started);
                return first;
            }
        }
        pipeline.recordValidatedFramePublished(generation, sequence, true, now);
        metrics.timings().framePublished();
        metrics.timings().recordStage(SessionMetrics.Stage.PIXEL_COMMIT, System.nanoTime() - started);
        listener.onValidatedFrame(meta, framebuffer.width(), framebuffer.height(), patches, pixels, false);
        return false;
    }

    void mark(DecodeResult result, long decodedAtNs) {
        if (deferred()) damage.mark(result, decodedAtNs);
    }

    List<FrameRegion> legacyPatches() { return legacy == null ? null : legacy.patches(); }

    List<FrameRegion> appendLegacyPatches(List<FrameRegion> patches, DecodeResult result,
                                          boolean sameGeometry, long dirtyPixels) {
        return patches == null ? null : legacy.append(patches, result, sameGeometry, dirtyPixels);
    }

    SnapshotRequest takeLegacySnapshot() {
        if (deferred()) return null;
        SnapshotRequest request = pendingLocalSnapshot.getAndSet(null);
        return SnapshotRequest.matches(request, framebuffer) ? request : null;
    }

    void updateFinished(long generation, boolean first) {
        if (damage != null) damage.readerFinished(metrics.timings());
        retry.readerFinished();
        boolean waiting = retry.consume();
        if ((generation > 0 || waiting) && available.getAsBoolean()) {
            retry.woke();
            listener.onFrameAvailable(framebuffer.generation(), first);
        }
    }

    Layout prepareResize(int width, int height) throws InterruptedIOException {
        if (!deferred()) handoff.enter(this, () -> closed);
        return Layout.prepare(width, height, damage, metrics.timings());
    }

    long install(Layout layout) throws InterruptedIOException {
        long generation = layout.install(framebuffer, damage);
        pendingLocalSnapshot.set(null);
        committedFrame = null;
        return generation;
    }

    boolean reserveCodecScratch(long bytes) {
        return codecScratchReservation.test(bytes);
    }

    void readerStopped() {
        framebuffer.lock();
        try {
            framebuffer.releaseStorage();
        } finally {
            framebuffer.unlock();
        }
        if (damage != null) damage.readerStopped(metrics.timings());
        else handoff.release(this);
    }

    void close() {
        closed = true;
        handoff.cancelled();
        if (deferred()) damage.close(metrics.timings());
        pendingLocalSnapshot.set(null);
    }

    void trimBuffers() {
        if (deferred()) {
            damage.trimBuffers();
            if (retry.consume()) notifyPendingFrame(framebuffer.generation());
        }
    }
}
