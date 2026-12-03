package io.github.externalvnc.service;

import io.github.externalvnc.common.FrameRecoveryStatus;
import io.github.externalvnc.common.FrameSyncState;

/**
 * Service-layer arbitration and fencing coordinator between frame recovery, user controls, and
 * automatic adaptive traffic control (FR-12).
 *
 * <p>Enforces the strict priority order:
 * {@code Termination / Critical Input > User Recovery (Manual Refresh / Reconnect) >
 * Frame Recovery (L1..L4) > User Quality / Display / Encoding Change > Automatic Traffic Adjustment}.
 *
 * <p>Every asynchronous traffic or encoding action carries a full 6-tuple {@link TaskToken}
 * {@code (sessionId, transportEpoch, frameGeneration, outputGeneration, trafficActionToken,
 * encodingSwitchGeneration)} so callbacks from superseded sessions, reconnects, output switches, or
 * preempted actions are cleanly discarded.
 */
final class TrafficActionCoordinator {
    record TaskToken(
            long sessionId,
            long transportEpoch,
            long frameGeneration,
            long outputGeneration,
            long trafficActionToken,
            long encodingSwitchGeneration) { }

    private TaskToken activeToken;
    private long encodingSwitchGeneration;

    /**
     * Returns true whenever automatic traffic adjustments MUST pause to avoid conflicting with
     * frame sync, recovery probing/execution, reconnection, or Pad/HDMI output transitions.
     */
    static boolean shouldPauseAutoTraffic(boolean connected,
                                          boolean manualReconnect,
                                          boolean outputSwitching,
                                          FrameSyncState sync,
                                          FrameRecoveryStatus recovery) {
        if (!connected || manualReconnect || outputSwitching) return true;
        if (sync != FrameSyncState.SYNCED) return true;
        if (recovery == null) return false;
        if (recovery.recovering() || recovery.exhausted()) return true;
        return switch (recovery.healthState()) {
            case WAITING_SEED, RECOVERING, RECOVERY_EXHAUSTED, RECEIVE_STALLED,
                    PUBLISH_STALLED, APPLY_STALLED, DRAW_STALLED, SUSPENDED -> true;
            case SUSPECTED -> recovery.activeLevel() != io.github.externalvnc.common.FrameRecoveryLevel.NONE
                    || recovery.manual();
            case CURRENT, IDLE, DECODE_SLOW -> recovery.manual()
                    && recovery.phase() != FrameRecoveryStatus.Phase.IDLE
                    && recovery.phase() != FrameRecoveryStatus.Phase.SUCCEEDED
                    && recovery.phase() != FrameRecoveryStatus.Phase.CANCELLED;
        };
    }

    synchronized TaskToken beginAction(long sessionId,
                                       long transportEpoch,
                                       long frameGeneration,
                                       long outputGeneration,
                                       long trafficActionToken,
                                       boolean isEncodingSwitch) {
        if (isEncodingSwitch) encodingSwitchGeneration++;
        activeToken = new TaskToken(sessionId, transportEpoch, frameGeneration, outputGeneration,
                trafficActionToken, encodingSwitchGeneration);
        return activeToken;
    }

    /** Returns true ONLY if all 6 identity dimensions still match the current active context. */
    synchronized boolean matchesCurrent(TaskToken token,
                                        long sessionId,
                                        long transportEpoch,
                                        long frameGeneration,
                                        long outputGeneration) {
        if (token == null || activeToken == null) return false;
        return token.equals(activeToken)
                && token.sessionId() == sessionId
                && token.transportEpoch() == transportEpoch
                && token.frameGeneration() == frameGeneration
                && token.outputGeneration() == outputGeneration
                && token.encodingSwitchGeneration() == encodingSwitchGeneration;
    }

    synchronized long currentEncodingSwitchGeneration() {
        return encodingSwitchGeneration;
    }

    synchronized boolean hasActiveAction() {
        return activeToken != null;
    }

    /** Preempts any in-flight automatic traffic action when higher-priority work takes over. */
    synchronized TaskToken clearActive() {
        TaskToken previous = activeToken;
        activeToken = null;
        return previous;
    }

    synchronized void resetForNewTransport() {
        activeToken = null;
        encodingSwitchGeneration++;
    }
}
