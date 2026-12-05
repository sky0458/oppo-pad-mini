package io.github.externalvnc.service;

import io.github.externalvnc.common.FrameSyncState;
import java.util.ArrayDeque;
import java.util.concurrent.TimeUnit;

/**
 * Single explicit owner of UI frame synchronization, applied/drawn sequence tracking, and
 * untrusted-delta suppression state within one {@link SessionService} (FR-08, FR-11).
 */
final class FrameSyncCoordinator {
    private volatile FrameSyncState sync = FrameSyncState.WAITING_SEED;
    private volatile boolean recoveryInProgress;
    private volatile boolean suppressUntrustedDeltas;
    private volatile boolean autoRecoveryExhausted;
    private volatile long appliedGeneration = -1L;
    private long appliedSequence;
    private long drawnSequence;
    private long lastDraw;
    private long synchronizedAt;
    private final ArrayDeque<Long> manualRenderAttempts = new ArrayDeque<>(2);

    FrameSyncState sync() { return sync; }
    boolean isRecoveryInProgress() { return recoveryInProgress; }
    boolean isSuppressingUntrustedDeltas() { return suppressUntrustedDeltas; }
    boolean isAutoRecoveryExhausted() { return autoRecoveryExhausted; }
    long appliedGeneration() { return appliedGeneration; }
    long appliedSequence() { return appliedSequence; }
    long drawnSequence() { return drawnSequence; }
    long lastDraw() { return lastDraw; }
    long synchronizedAt() { return synchronizedAt; }

    boolean needsBaseline(long generation) {
        return suppressUntrustedDeltas
                || autoRecoveryExhausted
                || sync != FrameSyncState.SYNCED
                || appliedGeneration != generation;
    }

    void resetForNewTransport() {
        recoveryInProgress = false;
        suppressUntrustedDeltas = false;
        autoRecoveryExhausted = false;
    }

    void resetForAttach() {
        recoveryInProgress = false;
        suppressUntrustedDeltas = false;
        autoRecoveryExhausted = false;
    }

    void resetWaiting(FrameSyncState next, long nowNs) {
        sync = next;
        appliedGeneration = -1L;
        appliedSequence = 0L;
        drawnSequence = 0L;
        lastDraw = nowNs;
        synchronizedAt = 0L;
    }

    void clearManualRefreshBlocks() {
        autoRecoveryExhausted = false;
        suppressUntrustedDeltas = false;
    }

    void setRecoverySuppression(boolean suppress, boolean exhausted, boolean recovering) {
        suppressUntrustedDeltas = suppress;
        autoRecoveryExhausted = exhausted;
        recoveryInProgress = recovering;
    }

    void setRecoveryFlags(boolean recovering, boolean exhausted) {
        recoveryInProgress = recovering;
        autoRecoveryExhausted = exhausted;
    }

    void resetManualRenderBudget() { manualRenderAttempts.clear(); }

    boolean admitManualRenderRecovery(long now) {
        while (!manualRenderAttempts.isEmpty()
                && now - manualRenderAttempts.peekFirst() >= TimeUnit.SECONDS.toNanos(30))
            manualRenderAttempts.removeFirst();
        boolean exhausted = manualRenderAttempts.size() >= 2;
        enterManualRenderRecovery(exhausted);
        if (!exhausted) manualRenderAttempts.addLast(now);
        return !exhausted;
    }

    void enterManualRenderRecovery(boolean exhausted) {
        autoRecoveryExhausted = exhausted;
        suppressUntrustedDeltas = true;
        recoveryInProgress = !exhausted;
    }

    void clearRecoveryInProgress() {
        recoveryInProgress = false;
    }

    void resetSynchronizedAt() {
        synchronizedAt = 0L;
    }

    /**
     * Records a UI-applied frame and returns true when a complete baseline transitions the UI into
     * (or restores) {@link FrameSyncState#SYNCED}.
     */
    boolean onFrameApplied(long generation, long sequence, boolean isCompleteBaseline, long nowNs) {
        appliedSequence = sequence;
        if (isCompleteBaseline && (sync != FrameSyncState.SYNCED || appliedGeneration != generation
                || suppressUntrustedDeltas || autoRecoveryExhausted || recoveryInProgress)) {
            appliedGeneration = generation;
            synchronizedAt = lastDraw = nowNs;
            sync = FrameSyncState.SYNCED;
            recoveryInProgress = false;
            suppressUntrustedDeltas = false;
            autoRecoveryExhausted = false;
            return true;
        }
        return false;
    }

    boolean onFrameDrawn(long sequence, long nowNs) {
        if (sequence <= drawnSequence) return false;
        drawnSequence = sequence;
        lastDraw = nowNs;
        return true;
    }
}
