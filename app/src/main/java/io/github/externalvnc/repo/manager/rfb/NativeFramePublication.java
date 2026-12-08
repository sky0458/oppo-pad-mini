package io.github.externalvnc.repo.manager.rfb;

import io.github.externalvnc.common.DesktopEvents;
import io.github.externalvnc.common.FrameDelivery;
import io.github.externalvnc.common.FrameMetadata;
import io.github.externalvnc.common.FramePipelineProgress;
import io.github.externalvnc.common.OperationIdentity;
import io.github.externalvnc.common.SessionMetrics;
import io.github.externalvnc.repo.manager.rfb.codec.NativeWireSession;
import java.io.IOException;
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
    private FrameMetadata latest;
    private NativeFrameDelivery inFlight;
    private FramebufferPresentation.SnapshotRequest snapshot;
    private long pixelSequence, pixelAt, encodingSequence, encodingObservation;
    private long appliedSequence, appliedOutput, outputToken;
    private int pendingPixels;
    private boolean closed, readerStopped;

    NativeFramePublication(NativeWireSession wire, FramebufferState geometry, DesktopEvents listener,
                           FramePipelineProgress pipeline, SessionMetrics metrics, PixelResourceHandoff handoff,
                           Object reservation, long epoch) {
        this.wire = wire;
        this.geometry = geometry;
        this.listener = listener;
        this.pipeline = pipeline;
        this.metrics = metrics;
        this.handoff = handoff;
        this.reservation = reservation;
        this.epoch = epoch;
    }

    synchronized PixelDataPlane.Commit commit(FrameUpdateEvidence.Snapshot evidence,
                                               Consumer<FrameMetadata> beforePublish) throws IOException {
        var outcome = wire.finishUpdate();
        if (closed || outcome.sequence() == 0) return PixelDataPlane.Commit.none();
        long sequence = outcome.sequence();
        boolean first = latest == null;
        long now = pipeline.nowNs();
        var meta = FrameMetadata.trusted(epoch, evidence.generation(), sequence, evidence.decodedAtNs(), now,
                true, false, evidence.hasPixels(), evidence.encodingObservation());
        beforePublish.accept(meta);
        latest = meta;
        if (evidence.hasPixels()) {
            pixelSequence = sequence;
            pixelAt = evidence.decodedAtNs();
            pendingPixels = (int) Math.min((long) geometry.width() * geometry.height(),
                    pendingPixels + evidence.pixels());
        }
        if (evidence.encodingObservation() > 0) {
            encodingSequence = sequence;
            encodingObservation = evidence.encodingObservation();
        }
        pipeline.recordTrustedFrameDecoded(meta.frameGeneration(), sequence, true, now);
        pipeline.recordPendingPixels(meta.frameGeneration(), pendingPixels, pixelAt);
        metrics.timings().frameCommitted();
        boolean notify = first || evidence.hasPixels();
        return new PixelDataPlane.Commit(notify, first, notify ? meta.frameGeneration() : 0);
    }

    synchronized FrameDelivery acquire(long generation, long output, boolean baseline) {
        if (closed || latest == null || latest.frameGeneration() != generation || output <= 0 || inFlight != null)
            return null;
        boolean rebuild = baseline || output != appliedOutput || snapshot != null;
        if (!rebuild && pixelSequence <= appliedSequence) return null;
        if (rebuild || outputToken == 0) outputToken++;
        var held = wire.acquirePublished(outputToken);
        if (held == null) return null;
        if (held.lease().sequence() != latest.frameSequence()) {
            held.close();
            throw new IllegalStateException("Native production metadata mismatch");
        }
        var meta = deliveryMetadata();
        inFlight = new NativeFrameDelivery(held, meta, geometry.width(), geometry.height(), output, this::finished);
        pipeline.recordValidatedFramePublished(generation, meta.frameSequence(), true, meta.publishedAtNs());
        metrics.timings().framePublished();
        return inFlight;
    }

    private FrameMetadata deliveryMetadata() {
        boolean pixels = pixelSequence > appliedSequence;
        long observed = encodingSequence > appliedSequence ? encodingObservation : 0;
        var meta = FrameMetadata.trusted(epoch, latest.frameGeneration(), latest.frameSequence(),
                pixels ? pixelAt : 0, pipeline.nowNs(), true, false, pixels, observed);
        return snapshot == null ? meta : meta.forSnapshot(snapshot.identity());
    }

    private void finished(NativeFrameDelivery delivery, boolean applied) {
        boolean wake;
        synchronized (this) {
            if (inFlight != delivery) return;
            inFlight = null;
            if (applied && current(delivery)) acknowledge(delivery);
            releaseIfRetired();
            wake = !closed && latest != null && (pixelSequence > appliedSequence || snapshot != null);
        }
        if (wake) listener.onFrameAvailable(delivery.metadata().frameGeneration(), false);
    }

    private boolean current(NativeFrameDelivery delivery) {
        return latest != null && delivery.metadata().frameGeneration() == latest.frameGeneration();
    }

    private void acknowledge(NativeFrameDelivery delivery) {
        var meta = delivery.metadata();
        appliedSequence = meta.frameSequence();
        appliedOutput = delivery.output();
        if (pixelSequence <= appliedSequence) pendingPixels = 0;
        if (snapshot != null && meta.snapshotIdentity() == snapshot.identity()) snapshot = null;
        pipeline.recordPendingPixels(meta.frameGeneration(), pendingPixels, pendingPixels == 0 ? 0 : pixelAt);
    }

    boolean requestSnapshot(long generation, OperationIdentity identity) {
        long current;
        synchronized (this) {
            current = geometry.generation();
            if (closed || (generation > 0 && current != generation)) return false;
            snapshot = FramebufferPresentation.SnapshotRequest.newest(snapshot,
                    new FramebufferPresentation.SnapshotRequest(current, identity));
        }
        listener.onFrameAvailable(current, true);
        return true;
    }

    synchronized void invalidate() {
        latest = null;
        snapshot = null;
        pixelSequence = pixelAt = encodingSequence = encodingObservation = appliedSequence = appliedOutput = 0;
        pendingPixels = 0;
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
