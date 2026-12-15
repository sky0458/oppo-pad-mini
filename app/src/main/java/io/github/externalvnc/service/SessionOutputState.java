package io.github.externalvnc.service;

import io.github.externalvnc.common.FramePipelineProgress;
import io.github.externalvnc.common.FramePipelineProgress.OutputType;

/** The UI owns binding changes. Delivery and recovery threads read the published generation. */
final class SessionOutputState {
    private OutputType type = OutputType.PAD;
    private long viewerGeneration;
    private final java.util.concurrent.atomic.AtomicLong revision = new java.util.concurrent.atomic.AtomicLong();
    private volatile boolean visible, visibilityKnown, nativeSurfaceCapable;
    private boolean switching, viewerControlsBound, keyboardFilterEnabled;
    private long inputProofRevision = -1L, inputProofEpoch, inputProofGeneration;
    private int refreshLimit = 90;

    record Transition(boolean rebind, boolean wake, boolean releaseInput) { }

    Transition update(OutputType requested, long generation, boolean visible, boolean switching) {
        boolean wasVisible = this.visible;
        boolean wasInteractive = canPresent() && !this.switching;
        OutputType next = requested == null ? OutputType.PAD : requested;
        long nextGeneration = Math.max(0, generation);
        boolean changed = next != type || nextGeneration != viewerGeneration;
        type = next;
        viewerGeneration = nextGeneration;
        visibility(visible);
        viewerControlsBound = true;
        this.switching = switching;
        if (changed) revision.incrementAndGet();
        return new Transition(changed, changed || wasVisible != visible,
                changed || (wasInteractive && (!visible || switching)));
    }

    Transition expectDraws(boolean value) {
        boolean release = !value && canPresent();
        visibility(value);
        return new Transition(false, true, release);
    }

    private void visibility(boolean value) {
        visible = value;
        visibilityKnown = true;
    }

    void enableNativeSurfaceDelivery() { nativeSurfaceCapable = true; }
    boolean nativeSurfaceCapable() { return nativeSurfaceCapable; }

    void hideWhileDetached() { visible = false; }
    Transition rebind() {
        revision.incrementAndGet();
        return new Transition(true, true, true);
    }
    long revision() { return revision.get(); }
    boolean visible() { return visible; }
    boolean canPresent() { return !visibilityKnown || visible; }
    boolean switching() { return switching; }

    boolean keyboardFilterEnabled() { return keyboardFilterEnabled; }

    boolean changeKeyboardFilter(boolean enabled) {
        boolean release = keyboardFilterEnabled && !enabled;
        keyboardFilterEnabled = enabled;
        return release;
    }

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
