package io.github.externalvnc.repo.manager.rfb;

import io.github.externalvnc.common.DesktopEvents;
import io.github.externalvnc.common.FrameCapture;
import io.github.externalvnc.common.FrameMetadata;
import io.github.externalvnc.common.FramePipelineProgress;
import io.github.externalvnc.common.FrameRegion;
import io.github.externalvnc.common.LogLevel;
import io.github.externalvnc.common.OperationIdentity;
import io.github.externalvnc.common.SessionMetrics;
import io.github.externalvnc.repo.manager.rfb.codec.DecodeResult;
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
            pendingLocalSnapshot.accumulateAndGet(request, FramebufferPresentation::latestSnapshot);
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
        if (!acquired) {
            if (!canPublishSnapshot(request)) return false;
            pendingLocalSnapshot.accumulateAndGet(request, FramebufferPresentation::latestSnapshot);
            return true;
        }
        try {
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
        } finally {
            framebuffer.unlock();
        }
    }

    boolean deferred() { return damage != null; }

    FrameCapture capture(long generation, boolean baseline) {
        if (damage == null || !available.getAsBoolean()) return null;
        long started = System.nanoTime();
        retryCapture.set(true);
        try {
            if (!framebuffer.tryLock(40)) return null;
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            return null;
        }
        long lockedAt = System.nanoTime();
        retryCapture.set(false);
        try {
            return captureTrustedFrame(generation, baseline);
        } finally {
            framebuffer.unlock();
            metrics.timings().recordStage(SessionMetrics.Stage.LOCK_WAIT, lockedAt - started);
            metrics.timings().recordStage(SessionMetrics.Stage.LOCK_HELD, System.nanoTime() - lockedAt);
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
        FrameCapture capture = damage.capture(framebuffer, meta, baseline || rebuilding, rebuilding, metrics,
                () -> notifyPendingFrame(generation));
        if (capture != null) {
            lastCapturedSequence = sequence;
            if (rebuilding) pendingLocalSnapshot.compareAndSet(snapshot, null);
            pipeline.recordValidatedFramePublished(generation, meta.frameSequence(), true, now);
            pipeline.recordPendingPixels(generation, damage.pendingPixels(), damage.pendingSince());
            metrics.timings().framePublished();
        }
        return capture;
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
        metrics.timings().frameCommitted();
        long generation = meta.frameGeneration();
        long sequence = meta.frameSequence();
        long now = meta.publishedAtNs();
        if (deferred()) {
            boolean first = committedFrame == null;
            committedFrame = meta;
            pipeline.recordTrustedFrameDecoded(generation, sequence, true, now);
            pipeline.recordPendingPixels(generation, damage.pendingPixels(), damage.pendingSince());
            return first;
        }
        pipeline.recordValidatedFramePublished(generation, sequence, true, now);
        metrics.timings().framePublished();
        listener.onValidatedFrame(meta, framebuffer.width(), framebuffer.height(), patches, pixels, false);
        return false;
    }

    void mark(DecodeResult result, long decodedAtNs) {
        if (deferred()) damage.mark(result, decodedAtNs);
    }

    SnapshotRequest takeLegacySnapshot() {
        if (deferred()) return null;
        SnapshotRequest request = pendingLocalSnapshot.getAndSet(null);
        return matchesSnapshot(request) ? request : null;
    }

    void updateFinished(long generation, boolean first) {
        if (generation > 0 || retryCapture.getAndSet(false))
            listener.onFrameAvailable(framebuffer.generation(), first);
    }

    void reset(long generation, int width, int height) {
        pendingLocalSnapshot.set(null);
        committedFrame = null;
        if (deferred()) damage.reset(generation, width, height);
    }

    void close() {
        if (deferred()) damage.close();
    }
}
