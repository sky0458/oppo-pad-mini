package io.github.externalvnc.repo.manager.rfb;

import io.github.externalvnc.common.DesktopEvents;
import io.github.externalvnc.common.BusinessException;
import io.github.externalvnc.common.FrameCapture;
import io.github.externalvnc.common.FrameMetadata;
import io.github.externalvnc.common.FramePipelineProgress;
import io.github.externalvnc.common.FrameRegion;
import io.github.externalvnc.common.LogLevel;
import io.github.externalvnc.common.OperationIdentity;
import io.github.externalvnc.common.PixelCopyStats.Cause;
import io.github.externalvnc.common.SessionMetrics;
import io.github.externalvnc.repo.manager.rfb.codec.DecodeResult;
import io.github.externalvnc.repo.manager.rfb.codec.DecodeException;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;

/** Owns trusted pixel publication and explicit local snapshots within one RFB transport. */
final class FramebufferPresentation {
    record SnapshotRequest(long generation, OperationIdentity identity) { }

    private final FramebufferState framebuffer;
    private final DesktopEvents listener;
    private final FramePipelineProgress pipeline;
    private final SessionMetrics metrics;
    private final BooleanSupplier available;
    private final FramebufferDamage damage;
    private final AtomicBoolean retryCapture = new AtomicBoolean();
    private final AtomicReference<SnapshotRequest> pendingLocalSnapshot = new AtomicReference<>();
    // Protected by the framebuffer lock along with canonical pixel data.
    private FrameMetadata committedFrame;
    private long lastCapturedSequence;
    private long baselineGeneration, baselineOutput;

    FramebufferPresentation(FramebufferState framebuffer, DesktopEvents listener, FramePipelineProgress pipeline,
                            SessionMetrics metrics, BooleanSupplier available) {
        this.framebuffer = framebuffer;
        this.listener = listener;
        this.pipeline = pipeline;
        this.metrics = metrics;
        this.available = available;
        damage = listener.usesFrameCapture() ? new FramebufferDamage() : null;
    }

    boolean requestSnapshot(long generation, OperationIdentity identity) {
        SnapshotRequest request = new SnapshotRequest(generation, identity);
        if (!canPublishSnapshot(request)) return false;
        if (deferred()) {
            if (!deferSnapshot(request)) return false;
            listener.onFrameAvailable(framebuffer.generation(), true);
            return true;
        }
        boolean acquired;
        try {
            acquired = framebuffer.tryLock(200);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            return false;
        }
        if (!acquired) return deferSnapshot(request);
        try {
            return publishLegacySnapshot(request);
        } finally {
            framebuffer.unlock();
        }
    }

    private boolean deferSnapshot(SnapshotRequest request) {
        if (!canPublishSnapshot(request)) return false;
        pendingLocalSnapshot.accumulateAndGet(request, FramebufferPresentation::latestSnapshot);
        return true;
    }

    private boolean publishLegacySnapshot(SnapshotRequest request) {
        if (framebuffer.updateInProgress()) return deferSnapshot(request);
        if (!canPublishSnapshot(request)) return false;
        FramebufferState.FullSnapshot snap = framebuffer.snapshotFullLocked();
        if (snap == null) return false;
        long now = pipeline.nowNs();
        pipeline.recordValidatedFramePublished(snap.generation(), snap.sequence(), true, now);
        listener.onDiagnostic(LogLevel.DEBUG, "FRAME_SYNC",
                "Local frame snapshot published gen=" + snap.generation()
                        + " seq=" + snap.sequence() + " size=" + snap.width() + "x" + snap.height());
        FrameMetadata meta = FrameMetadata.trusted(0L, snap.generation(), snap.sequence(), 0L, now,
                true, false, false, 0L);
        listener.onValidatedFrame(meta.forSnapshot(request.identity()), snap.width(), snap.height(), null, snap.pixels(), true);
        return true;
    }

    boolean deferred() { return damage != null; }

    FrameCapture capture(long generation, boolean baseline) {
        if (damage == null || !available.getAsBoolean()) return null;
        long started = System.nanoTime();
        retryCapture.set(true);
        try {
            if (!framebuffer.tryLock(40)) {
                metrics.timings().captureLockMissed(System.nanoTime() - started);
                return null;
            }
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            return null;
        }
        long lockedAt = System.nanoTime();
        try {
            if (framebuffer.updateInProgress()) {
                metrics.timings().captureDeferred();
                return null;
            }
            retryCapture.set(false);
            return captureTrustedFrame(generation, baseline);
        } finally {
            framebuffer.unlock();
            metrics.timings().recordLock(lockedAt - started, System.nanoTime() - lockedAt, false);
        }
    }

    private FrameCapture captureTrustedFrame(long generation, boolean baseline) {
        if (generation != framebuffer.generation() || !framebuffer.isComplete() || committedFrame == null) return null;
        SnapshotRequest snapshot = pendingLocalSnapshot.get();
        boolean rebuilding = matchesSnapshot(snapshot);
        long now = pipeline.nowNs();
        long sequence = rebuilding || committedFrame.frameSequence() <= lastCapturedSequence
                ? framebuffer.nextSequence() : committedFrame.frameSequence();
        FrameMetadata meta = rebuilding
                ? FrameMetadata.trusted(0, generation, sequence, 0, now, true, false, false, 0)
                        .forSnapshot(snapshot.identity())
                : committedFrame.publishedAt(sequence, now);
        long output = baseline ? pipeline.snapshot().outputGeneration() : 0;
        Cause reason = baselineCause(generation, output, baseline, rebuilding);
        FrameCapture capture = damage.capture(framebuffer, meta, reason, rebuilding, metrics,
                () -> notifyPendingFrame(framebuffer.generation()));
        if (capture != null) captured(meta, baseline, output, rebuilding ? snapshot : null);
        return capture;
    }

    private void captured(FrameMetadata meta, boolean baseline, long output, SnapshotRequest snapshot) {
        long generation = meta.frameGeneration();
        lastCapturedSequence = meta.frameSequence();
        if (baseline) {
            baselineGeneration = generation;
            baselineOutput = output;
        }
        if (snapshot != null) pendingLocalSnapshot.compareAndSet(snapshot, null);
        pipeline.recordValidatedFramePublished(generation, meta.frameSequence(), true, meta.publishedAtNs());
        pipeline.recordPendingPixels(generation, damage.pendingPixels(), damage.pendingSince());
        metrics.timings().framePublished();
    }

    private Cause baselineCause(long generation, long output, boolean baseline, boolean rebuilding) {
        if (rebuilding) return Cause.RECOVERY_SNAPSHOT;
        if (!baseline) return null;
        return baselineGeneration == generation && baselineOutput != output ? Cause.OUTPUT_REBIND : Cause.INITIAL_BASELINE;
    }

    private boolean matchesSnapshot(SnapshotRequest snapshot) {
        return snapshot != null && (snapshot.generation() <= 0 || snapshot.generation() == framebuffer.generation());
    }

    private void notifyPendingFrame(long generation) {
        if (available.getAsBoolean() && generation == framebuffer.generation()) {
            pipeline.recordPendingPixels(generation, damage.pendingPixels(), damage.pendingSince());
            listener.onFrameAvailable(generation, false);
        }
    }

    private boolean canPublishSnapshot(SnapshotRequest request) {
        return available.getAsBoolean()
                && (request.generation() <= 0L || framebuffer.generation() == request.generation());
    }

    private static SnapshotRequest latestSnapshot(SnapshotRequest previous, SnapshotRequest next) {
        if (previous == null || previous.identity() == null) return next;
        if (next.identity() == null || next.identity().operationToken() < previous.identity().operationToken()) return previous;
        return next;
    }

    boolean commit(FrameMetadata meta, List<FrameRegion> patches, int[] pixels) {
        long started = System.nanoTime();
        metrics.timings().frameCommitted();
        long generation = meta.frameGeneration();
        long sequence = meta.frameSequence();
        long now = meta.publishedAtNs();
        if (deferred()) {
            boolean first = committedFrame == null;
            committedFrame = meta;
            pipeline.recordTrustedFrameDecoded(generation, sequence, true, now);
            pipeline.recordPendingPixels(generation, damage.pendingPixels(), damage.pendingSince());
            metrics.timings().recordStage(SessionMetrics.Stage.PIXEL_COMMIT, System.nanoTime() - started);
            return first;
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

    List<FrameRegion> legacyPatches() {
        return !deferred() && framebuffer.isComplete() && listener.usesFrameRegions() ? new ArrayList<>() : null;
    }

    List<FrameRegion> appendLegacyPatches(List<FrameRegion> patches, DecodeResult result,
                                          boolean sameGeometry, long dirtyPixels) {
        if (patches == null) return null;
        List<DecodeResult.DirtyRect> dirtyRects = result.dirtyRects();
        if (!sameGeometry || dirtyRects.isEmpty() || patches.size() + dirtyRects.size() > 128
                || dirtyPixels > framebuffer.pixels().length) return null;
        for (DecodeResult.DirtyRect dirty : dirtyRects) {
            patches.add(framebuffer.snapshotRegion(dirty.x(), dirty.y(), dirty.width(), dirty.height()));
        }
        return patches;
    }

    SnapshotRequest takeLegacySnapshot() {
        if (deferred()) return null;
        SnapshotRequest request = pendingLocalSnapshot.getAndSet(null);
        return matchesSnapshot(request) ? request : null;
    }

    void updateFinished(long generation, boolean first) {
        if (damage != null) damage.readerFinished(metrics.timings());
        boolean waiting = retryCapture.getAndSet(false);
        if (generation > 0 || waiting)
            listener.onFrameAvailable(framebuffer.generation(), first);
    }

    void reset(long generation, int width, int height) {
        pendingLocalSnapshot.set(null);
        committedFrame = null;
        if (deferred()) damage.reset(generation, width, height);
    }

    long resize(int width, int height) throws DecodeException {
        int pixels = FramebufferState.checkedPixels(width, height);
        if (damage != null) damage.reserveGeometry((long) pixels * Integer.BYTES, metrics.timings());
        try {
            long generation = framebuffer.resize(width, height);
            reset(generation, width, height);
            return generation;
        } catch (OutOfMemoryError exhausted) {
            throw new BusinessException(BusinessException.Code.FRAMEBUFFER_MEMORY_LIMIT, exhausted);
        } finally {
            if (damage != null) damage.cancelGeometry();
        }
    }

    void close() {
        if (deferred()) damage.close();
    }

    void trimBuffers() {
        if (deferred()) damage.trimBuffers();
    }
}
