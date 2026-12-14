package io.github.externalvnc.repo.manager.rfb;

import io.github.externalvnc.common.DesktopEvents;
import io.github.externalvnc.common.FrameDelivery;
import io.github.externalvnc.common.FrameMetadata;
import io.github.externalvnc.common.FramePipelineProgress;
import io.github.externalvnc.common.OperationIdentity;
import io.github.externalvnc.common.RendererRequest;
import io.github.externalvnc.common.SessionMetrics;
import io.github.externalvnc.repo.manager.rfb.codec.NativeWireSession;
import io.github.externalvnc.repo.manager.rfb.codec.DecodeException;
import java.io.IOException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.function.Consumer;

/** Short production metadata/lease fence; never held during socket I/O or resize waits. */
final class NativeFramePublication {
    private final NativeWireSession wire;
    private final FramebufferState geometry;
    private final DesktopEvents listener;
    private final FramePipelineProgress pipeline;
    private final SessionMetrics metrics;
    private final PixelResourceHandoff handoff;
    private final Object reservation;
    private final long epoch;
    private final RendererRequest renderer;
    private final NativePlaneMetrics nativeMetrics;
    private final StripePresentation stripes;
    private FrameMetadata latest;
    private FrameDelivery.NativeBacking backing = FrameDelivery.NativeBacking.HEAP;
    private NativeFrameDelivery inFlight;
    private FramebufferPresentation.SnapshotRequest snapshot, inFlightSnapshot;
    private long pixelSequence, pixelAt, encodingSequence, encodingObservation;
    private long changedSequence, changedAt;
    private long appliedSequence, appliedOutput, outputToken;
    private long sourceSequence, logicalSequence, lastDeliverySequence;
    private final PendingDamage pending = new PendingDamage();

    /** Reader commits and worker acknowledgements share the publication fence.
     * Keep the oldest remaining work, not the newest commit timestamp. Counts
     * remain capped affected-pixel estimates (not unique dirty pixels). */
    private static final class PendingDamage {
        private int pixels, followingPixels;
        private long oldest, followingOldest;

        void add(long affected, long capacity, long decodedAt, boolean captured) {
            if (pixels == 0) oldest = decodedAt;
            pixels = (int) Math.min(capacity, pixels + affected);
            if (captured) {
                if (followingPixels == 0) followingOldest = decodedAt;
                followingPixels = (int) Math.min(capacity, followingPixels + affected);
            }
        }

        void captured() {
            followingPixels = 0;
            followingOldest = 0;
        }

        void acknowledge(boolean covered) {
            pixels = covered ? 0 : followingPixels;
            oldest = covered ? 0 : followingOldest;
            captured();
        }

        void clear() { pixels = 0; oldest = 0; captured(); }
    }
    private boolean closed, readerStopped, geometryChanging;

    NativeFramePublication(NativeWireSession wire, FramebufferState geometry, DesktopEvents listener,
                           FramePipelineProgress pipeline, SessionMetrics metrics, PixelResourceHandoff handoff,
                           Object reservation, long epoch, NativePlaneMetrics nativeMetrics,
                           ScheduledExecutorService stripeTimer) {
        this.wire = wire;
        this.geometry = geometry;
        this.listener = listener;
        this.pipeline = pipeline;
        this.metrics = metrics;
        this.handoff = handoff;
        this.reservation = reservation;
        this.epoch = epoch;
        renderer = listener.rendererRequest();
        this.nativeMetrics = nativeMetrics;
        stripes = new StripePresentation(stripeTimer, pipeline::nowNs, nativeMetrics,
                generation -> listener.onFrameAvailable(generation, false));
    }

    PixelDataPlane.Commit commit(FrameUpdateEvidence.Snapshot evidence,
                                 Consumer<FrameMetadata> beforePublish) throws IOException {
        long start = System.nanoTime();
        synchronized (this) {
            long entered = System.nanoTime();
            try { return commitLocked(evidence, beforePublish); }
            finally {
                long held = System.nanoTime() - entered;
                nativeMetrics.publication(entered - start, held);
                metrics.timings().recordStage(SessionMetrics.Stage.PIXEL_COMMIT, held);
            }
        }
    }

    private PixelDataPlane.Commit commitLocked(FrameUpdateEvidence.Snapshot evidence,
                                               Consumer<FrameMetadata> beforePublish) throws IOException {
        var outcome = wire.finishUpdate();
        nativeMetrics.committed(outcome.sequence());
        if (outcome.affectedPixels() != evidence.pixels()) throw new IOException("Native transaction evidence mismatch");
        if (closed || outcome.sequence() == 0) return PixelDataPlane.Commit.none();
        sourceSequence = outcome.sequence();
        long sequence = logicalSequence = Math.max(sourceSequence, logicalSequence + 1);
        boolean first = latest == null;
        long now = pipeline.nowNs();
        var meta = FrameMetadata.trusted(epoch, evidence.generation(), sequence, evidence.decodedAtNs(), now,
                true, false, evidence.hasPixels(), evidence.encodingObservation());
        pipeline.recordValidPixelDecoded(evidence.decodedAtNs(), outcome.hasDamage(), evidence.mvs());
        beforePublish.accept(meta);
        latest = meta;
        boolean deliverPixels = recordCommitDelivery(evidence, outcome, first, sequence);
        pipeline.recordNativeFrameCommitted(meta, outcome.sequence(), deliverPixels);
        pipeline.recordPendingPixels(meta.frameGeneration(), pending.pixels, pending.oldest);
        metrics.timings().frameCommitted();
        boolean notify = first || deliverPixels
                && stripes.ready(evidence, outcome.hasDamage(), geometry.height(), now);
        nativeMetrics.sourceCommit(outcome.sequence(), outcome.hasDamage());
        return new PixelDataPlane.Commit(notify, first, notify ? meta.frameGeneration() : 0);
    }

    private boolean recordCommitDelivery(FrameUpdateEvidence.Snapshot evidence,
                                         NativeWireSession.UpdateOutcome outcome,
                                         boolean first, long sequence) {
        boolean deliverPixels = needsPixelDelivery(evidence, outcome, first);
        if (evidence.hasPixels() && !deliverPixels) nativeMetrics.noDamageSkipped();
        if (deliverPixels) {
            pixelSequence = sequence;
            pixelAt = evidence.decodedAtNs();
            if (first || outcome.hasDamage()) markChanged(sequence, pixelAt);
            pending.add(evidence.pixels(), (long) geometry.width() * geometry.height(),
                    pixelAt, inFlight != null);
        }
        if (evidence.encodingObservation() > 0) {
            encodingSequence = sequence;
            encodingObservation = evidence.encodingObservation();
        }
        return deliverPixels;
    }

    private void markChanged(long sequence, long at) {
        changedSequence = sequence;
        changedAt = at;
    }

    private boolean needsPixelDelivery(FrameUpdateEvidence.Snapshot evidence,
                                       NativeWireSession.UpdateOutcome outcome, boolean first) {
        return evidence.hasPixels() && (first || outcome.hasDamage()
                || evidence.encodingObservation() > 0 || snapshot != null || appliedOutput == 0
                || !pipeline.maySkipNativeNoDamage());
    }

    FrameDelivery acquire(long generation, long output, boolean baseline) {
        long start = System.nanoTime();
        synchronized (this) {
            long entered = System.nanoTime();
            try {
                var delivery = acquireLocked(generation, output, baseline);
                nativeMetrics.acquired(delivery != null, System.nanoTime() - start);
                return delivery;
            } finally {
                long held = System.nanoTime() - entered;
                nativeMetrics.publication(entered - start, held);
                metrics.timings().recordLock(entered - start, held, false);
            }
        }
    }

    private FrameDelivery acquireLocked(long generation, long output, boolean baseline) {
        if (!canAcquire(generation, output) || stripes.blocked()) return null;
        boolean rebuild = baseline || output != appliedOutput || snapshot != null;
        if (!prepareOutput(rebuild)) return null;
        var held = acquireVerifiedLease();
        return held == null ? null : publishDelivery(held, generation, output, rebuild);
    }

    /** Admission is independent of output rebuild and native lease ownership. */
    private boolean canAcquire(long generation, long output) {
        return !closed && latest != null && latest.frameGeneration() == generation
                && output > 0 && inFlight == null;
    }

    private boolean prepareOutput(boolean rebuild) {
        if (!rebuild && pixelSequence <= appliedSequence) return false;
        if (rebuild || outputToken == 0) outputToken++;
        return true;
    }

    private NativeWireSession.PublishedLease acquireVerifiedLease() {
        var held = wire.acquirePublished(outputToken);
        if (held == null) return null;
        if (held.lease().sequence() == sourceSequence) return held;
        held.close();
        throw new IllegalStateException("Native production metadata mismatch");
    }

    /** Transfer the lease only after metadata and publication accounting succeed. */
    private FrameDelivery publishDelivery(NativeWireSession.PublishedLease held, long generation, long output, boolean rebuild) {
        boolean transferred = false;
        try {
            var meta = deliveryMetadata();
            var delivery = new NativeFrameDelivery(held, meta, geometry.width(), geometry.height(), output,
                    latest.frameSequence(), rebuild, this::finished, nativeMetrics, backing, renderer);
            pipeline.recordValidatedFramePublished(generation, meta.frameSequence(), true, meta.publishedAtNs());
            metrics.timings().framePublished();
            inFlightSnapshot = snapshot;
            pending.captured();
            inFlight = delivery;
            transferred = true;
            return delivery;
        } finally {
            if (!transferred) held.close();
        }
    }

    private FrameMetadata deliveryMetadata() {
        boolean pixels = changedSequence > appliedSequence;
        long observed = encodingSequence > appliedSequence ? encodingObservation : 0;
        long sequence = Math.max(latest.frameSequence(), lastDeliverySequence + 1);
        logicalSequence = Math.max(logicalSequence, sequence);
        lastDeliverySequence = sequence;
        var meta = FrameMetadata.trusted(epoch, latest.frameGeneration(), sequence,
                pixels ? changedAt : 0, pipeline.nowNs(), true, false, pixels, observed);
        return snapshot == null ? meta : meta.forSnapshot(snapshot.identity());
    }

    private void finished(NativeFrameDelivery delivery, boolean applied) {
        long wake = 0;
        synchronized (this) {
            if (inFlight != delivery) return;
            inFlight = null;
            boolean clearedSnapshot = clearDeliveredSnapshot();
            if (current(delivery)) {
                if (applied) acknowledge(delivery);
                else appliedOutput = 0; // failed/abandoned system post invalidates output history
            }
            boolean newerSnapshot = snapshot != null;
            inFlightSnapshot = null;
            releaseIfRetired();
            if (needsWake(delivery, applied, newerSnapshot || clearedSnapshot)) wake = latest.frameGeneration();
        }
        if (wake > 0) listener.onFrameAvailable(wake, false);
    }

    private boolean clearDeliveredSnapshot() {
        if (snapshot == null || snapshot != inFlightSnapshot) return false;
        snapshot = null;
        return true;
    }

    private boolean needsWake(NativeFrameDelivery delivery, boolean applied, boolean retrySnapshot) {
        if (closed || latest == null) return false;
        if (!current(delivery) || applied) return pixelSequence > appliedSequence || snapshot != null;
        return pixelSequence > delivery.commitSequence() || retrySnapshot;
    }

    private boolean current(NativeFrameDelivery delivery) {
        return latest != null && delivery.metadata().frameGeneration() == latest.frameGeneration();
    }

    private void acknowledge(NativeFrameDelivery delivery) {
        var meta = delivery.metadata();
        appliedSequence = delivery.commitSequence();
        nativeMetrics.acknowledgedSource(delivery.nativeSequence());
        appliedOutput = delivery.output();
        pending.acknowledge(pixelSequence <= appliedSequence);
        pipeline.recordPendingPixels(meta.frameGeneration(), pending.pixels, pending.oldest);
    }

    boolean requestSnapshot(long generation, OperationIdentity identity) {
        long current;
        synchronized (this) {
            current = geometry.generation();
            if (closed || geometryChanging || (generation > 0 && current != generation)) return false;
            snapshot = FramebufferPresentation.SnapshotRequest.newest(snapshot,
                    new FramebufferPresentation.SnapshotRequest(current, identity));
        }
        listener.onFrameAvailable(current, true);
        return true;
    }

    synchronized void beginGeometryChange() {
        geometryChanging = true;
        invalidate();
    }

    synchronized long installGeometry(int width, int height, FrameDelivery.NativeBacking next) throws DecodeException {
        backing = next;
        long generation = geometry.installMetadata(width, height);
        geometryChanging = false;
        return generation;
    }

    private void invalidate() {
        latest = null;
        snapshot = null;
        changedSequence = changedAt = pixelSequence = pixelAt = encodingSequence = encodingObservation = appliedSequence = appliedOutput = 0;
        pending.clear();
        sourceSequence = logicalSequence = lastDeliverySequence = 0;
        stripes.reset();
    }

    synchronized void close() {
        closed = true;
        invalidate();
        handoff.cancelled();
    }

    synchronized void readerStopped() {
        readerStopped = true;
        closed = true;
        releaseIfRetired();
    }

    private void releaseIfRetired() {
        if (readerStopped && inFlight == null) handoff.release(reservation);
    }
}
