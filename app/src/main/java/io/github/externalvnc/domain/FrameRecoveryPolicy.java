package io.github.externalvnc.domain;

import io.github.externalvnc.common.BusinessException;
import io.github.externalvnc.common.FrameHealthState;
import io.github.externalvnc.common.FramePipelineProgress;
import io.github.externalvnc.common.FrameRecoveryLevel;
import io.github.externalvnc.common.RectangleProgress;

/**
 * Pure-Java policy selecting the lowest-cost valid recovery level for a detected frame fault
 * and enforcing strict boundaries against misattributing network/UI faults to codecs (FR-08).
 */
public final class FrameRecoveryPolicy {
    /**
     * Picks the starting recovery level based on the observed {@link FrameHealthState}.
     * Returns {@link FrameRecoveryLevel#NONE} when no recovery is needed or budgets are exhausted.
     */
    public FrameRecoveryLevel selectInitialLevel(
            FrameHealthState state,
            boolean suggestRemoteProbe,
            boolean framebufferComplete,
            boolean autoReconnect,
            boolean reconnectBudgetAvailable,
            FrameRecoveryBudget budget,
            long nowNs) {
        if (state == null || budget == null) return FrameRecoveryLevel.NONE;
        return switch (state) {
            case DRAW_STALLED -> {
                if (budget.canConsume(FrameRecoveryLevel.L1_LOCAL_REDRAW, nowNs)) {
                    yield FrameRecoveryLevel.L1_LOCAL_REDRAW;
                }
                if (framebufferComplete && budget.canConsume(FrameRecoveryLevel.L2_LOCAL_SNAPSHOT, nowNs)) {
                    yield FrameRecoveryLevel.L2_LOCAL_SNAPSHOT;
                }
                if (budget.canConsume(FrameRecoveryLevel.L3_REMOTE_REFRESH, nowNs)) {
                    yield FrameRecoveryLevel.L3_REMOTE_REFRESH;
                }
                yield FrameRecoveryLevel.NONE;
            }
            case PUBLISH_STALLED, APPLY_STALLED -> {
                if (framebufferComplete && budget.canConsume(FrameRecoveryLevel.L2_LOCAL_SNAPSHOT, nowNs)) {
                    yield FrameRecoveryLevel.L2_LOCAL_SNAPSHOT;
                }
                if (budget.canConsume(FrameRecoveryLevel.L3_REMOTE_REFRESH, nowNs)) {
                    yield FrameRecoveryLevel.L3_REMOTE_REFRESH;
                }
                yield FrameRecoveryLevel.NONE;
            }
            case SUSPECTED -> {
                if (suggestRemoteProbe && budget.canConsume(FrameRecoveryLevel.L3_REMOTE_REFRESH, nowNs)) {
                    yield FrameRecoveryLevel.L3_REMOTE_REFRESH;
                }
                yield FrameRecoveryLevel.NONE;
            }
            case RECEIVE_STALLED -> {
                if (budget.canConsume(FrameRecoveryLevel.L3_REMOTE_REFRESH, nowNs)) {
                    yield FrameRecoveryLevel.L3_REMOTE_REFRESH;
                }
                if (autoReconnect && reconnectBudgetAvailable) {
                    yield FrameRecoveryLevel.L4_RECONNECT_TRANSPORT;
                }
                yield FrameRecoveryLevel.NONE;
            }
            case WAITING_SEED -> {
                if (suggestRemoteProbe && budget.canConsume(FrameRecoveryLevel.L3_REMOTE_REFRESH, nowNs)) {
                    yield FrameRecoveryLevel.L3_REMOTE_REFRESH;
                }
                yield FrameRecoveryLevel.NONE;
            }
            case CURRENT, IDLE, DECODE_SLOW, SUSPENDED, RECOVERING, RECOVERY_EXHAUSTED ->
                    FrameRecoveryLevel.NONE;
        };
    }

    /**
     * Picks the next escalation level after {@code failedLevel} timed out or proved unavailable,
     * preventing infinite loops between L1–L3 and honoring {@code autoReconnect}.
     */
    public FrameRecoveryLevel selectNextEscalation(
            FrameRecoveryLevel failedLevel,
            FrameHealthState originState,
            boolean framebufferComplete,
            boolean autoReconnect,
            boolean reconnectBudgetAvailable,
            FrameRecoveryBudget budget,
            long nowNs) {
        if (failedLevel == null || budget == null) return FrameRecoveryLevel.NONE;
        return switch (failedLevel) {
            case L1_LOCAL_REDRAW -> {
                if (budget.canConsume(FrameRecoveryLevel.L1_LOCAL_REDRAW, nowNs)) {
                    yield FrameRecoveryLevel.L1_LOCAL_REDRAW;
                }
                if (framebufferComplete && budget.canConsume(FrameRecoveryLevel.L2_LOCAL_SNAPSHOT, nowNs)) {
                    yield FrameRecoveryLevel.L2_LOCAL_SNAPSHOT;
                }
                if (budget.canConsume(FrameRecoveryLevel.L3_REMOTE_REFRESH, nowNs)) {
                    yield FrameRecoveryLevel.L3_REMOTE_REFRESH;
                }
                yield FrameRecoveryLevel.NONE;
            }
            case L2_LOCAL_SNAPSHOT -> {
                if (budget.canConsume(FrameRecoveryLevel.L3_REMOTE_REFRESH, nowNs)) {
                    yield FrameRecoveryLevel.L3_REMOTE_REFRESH;
                }
                yield FrameRecoveryLevel.NONE;
            }
            case L3_REMOTE_REFRESH -> {
                if (budget.canConsume(FrameRecoveryLevel.L3_REMOTE_REFRESH, nowNs)) {
                    yield FrameRecoveryLevel.L3_REMOTE_REFRESH;
                }
                // Only escalate to L4 when the fault indicates remote delivery failure or exhausted seed wait,
                // and strictly honor autoReconnect + ReconnectBudget (FR-08 §5.26, UT-22).
                boolean remoteFault = originState == FrameHealthState.RECEIVE_STALLED
                        || originState == FrameHealthState.SUSPECTED
                        || originState == FrameHealthState.WAITING_SEED;
                if (remoteFault && autoReconnect && reconnectBudgetAvailable) {
                    yield FrameRecoveryLevel.L4_RECONNECT_TRANSPORT;
                }
                yield FrameRecoveryLevel.NONE;
            }
            case L4_RECONNECT_TRANSPORT, L5_ENCODING_FALLBACK, NONE -> FrameRecoveryLevel.NONE;
        };
    }

    /**
     * Pixel decode evidence stops a response deadline, not the independent apply deadline.
     * Control messages, all-skip updates and stale geometry cannot establish this evidence.
     */
    public boolean hasRemotePixelEvidence(FramePipelineProgress.Snapshot progress, long epoch, long generation,
                                          long priorPixelNs, long sendStartedNs) {
        return progress != null && progress.epoch() == epoch && progress.generation() == generation
                && progress.lastActualPixelChangeNs() > Math.max(priorPixelNs, sendStartedNs - 1);
    }

    /**
     * FIX-05/06: Distinguish active large-message progress from pathological micro-progress.
     * The earlier of recovery and message start anchors the hard extension ceiling.
     */
    public boolean allowsLargeMessageExtension(long nowNs, FramePipelineProgress.Snapshot progress,
                                               long recoveryStartNs, long stallTimeoutNs,
                                               long maxExtensionNs, long minBytesPerSec) {
        long waitStarted = Math.min(recoveryStartNs, progress.currentMsgStartNs());
        if (progress.currentMsgStartNs() <= 0L || nowNs - waitStarted >= maxExtensionNs) return false;
        RectangleProgress.Snapshot rect = progress.rectangle();
        if (rect != null && rect.active()) {
            return !rect.isBoundedStalled(stallTimeoutNs, maxExtensionNs, minBytesPerSec);
        }
        if (progress.readBlockedSinceNs() <= 0L) return true;
        return nowNs - Math.max(progress.lastNetReadNs(), progress.readBlockedSinceNs()) < stallTimeoutNs;
    }

    /** Never diagnose a remote response timeout for a request that was not flushed. */
    public String timeoutEvidence(FrameRecoveryLevel failed, boolean flushed, String reason) {
        return failed == FrameRecoveryLevel.L3_REMOTE_REFRESH && !flushed && "L3_TIMED_OUT".equals(reason)
                ? "L3_UNFLUSHED_TIMEOUT" : reason;
    }

    /** A delivery fault requires a transmitted request and no observed pixel response. */
    public FrameHealthState afterRemoteRefreshFailure(FrameHealthState origin, boolean flushed, boolean observedPixels) {
        return origin == FrameHealthState.SUSPECTED && flushed && !observedPixels
                ? FrameHealthState.RECEIVE_STALLED : origin;
    }

    /**
     * Encoding fallback (L5) is strictly restricted to explicit codec errors reported on
     * {@link BusinessException#encodingFailure()} (FR-08 §5.27, UT-23, UT-24).
     * Network drops, static desktop, unanswered input, and local draw stalls never downgrade codecs.
     */
    public boolean shouldTriggerEncodingFallback(BusinessException error,
                                                 EncodingFallbackState fallbackState,
                                                 boolean appleServer,
                                                 boolean receivedFirstValidFrame) {
        if (error == null || error.encodingFailure() == null || fallbackState == null) {
            return false;
        }
        return fallbackState.evaluateFailure(error, appleServer, receivedFirstValidFrame);
    }
}
