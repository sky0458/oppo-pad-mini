package io.github.externalvnc.service;

import io.github.externalvnc.common.FramePipelineProgress;
import io.github.externalvnc.common.FramePipelineProgress.OutputType;

/** The UI owns binding changes. Delivery and recovery threads read the published generation. */
final class SessionOutputState {
    private OutputType type = OutputType.PAD;
    private long viewerGeneration;
    private final java.util.concurrent.atomic.AtomicLong revision = new java.util.concurrent.atomic.AtomicLong();
    private volatile boolean visible, visibilityKnown, nativeSurfaceCapable;
    private boolean switching, viewerControlsBound;
    private long inputProofRevision = -1L, inputProofEpoch, inputProofGeneration;
    private int refreshLimit = 90;

    boolean update(OutputType requested, long generation, boolean visible, boolean switching) {
        OutputType next = requested == null ? OutputType.PAD : requested;
        long nextGeneration = Math.max(0, generation);
        boolean changed = next != type || nextGeneration != viewerGeneration;
        type = next;
        viewerGeneration = nextGeneration;
        visibility(visible);
        viewerControlsBound = true;
        this.switching = switching;
        if (changed) rebind();
        return changed;
    }

    void visibility(boolean value) {
        visible = value;
        visibilityKnown = true;
    }

    void enableNativeSurfaceDelivery() { nativeSurfaceCapable = true; }
    boolean nativeSurfaceCapable() { return nativeSurfaceCapable; }

    void hideWhileDetached() { visible = false; }
    void rebind() { revision.incrementAndGet(); }
    long revision() { return revision.get(); }
    boolean visible() { return visible; }
    boolean canPresent() { return !visibilityKnown || visible; }
    boolean switching() { return switching; }

    boolean acceptsInput(long epoch, long generation) {
        return canPresent() && !switching && (!viewerControlsBound
                || inputProofRevision == revision() && inputProofEpoch == epoch && inputProofGeneration == generation);
    }

    void recordInputProof(long proofRevision, long epoch, long generation) {
        if (!canPresent() || proofRevision != revision()) return;
        inputProofRevision = proofRevision;
        inputProofEpoch = epoch;
        inputProofGeneration = generation;
    }

    void publish(FramePipelineProgress pipeline, long now) {
        pipeline.recordOutputState(type, revision(), visible, switching, now);
    }

    boolean changeRefreshRate(float rate) {
        int limit = rate >= 1 ? Math.min(90, (int) rate) : 90;
        if (limit == refreshLimit) return false;
        refreshLimit = limit;
        return true;
    }

    int limit(int fps) { return Math.min(refreshLimit, fps); }
}
