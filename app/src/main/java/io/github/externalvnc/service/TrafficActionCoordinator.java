package io.github.externalvnc.service;

import io.github.externalvnc.common.FrameRecoveryStatus;
import io.github.externalvnc.common.FrameSyncState;
import io.github.externalvnc.common.OperationIdentity;
import io.github.externalvnc.common.OperationIdentity.OperationType;
import io.github.externalvnc.common.SessionMetrics;
import io.github.externalvnc.common.TrafficControlMode.ApplePushStatus;
import io.github.externalvnc.common.TrafficControlStatus;
import io.github.externalvnc.common.TrafficControlStatus.State;

/**
 * Service-layer arbitration and fencing coordinator between frame recovery, user controls, and
 * automatic adaptive traffic control (FR-05, FR-12, RT-29).
 *
 * <p>Enforces the strict priority order:
 * {@code Termination / Critical Input > User Recovery (Manual Refresh / Reconnect) >
 * Frame Recovery (L1..L4) > User Quality / Display / Encoding Change > Automatic Traffic Adjustment}.
 *
 * <p>Every asynchronous traffic or encoding action carries an {@link OperationIdentity}-backed
 * {@link TaskToken}. Only {@link OperationType#DISPLAY_SCOPE_SWITCH} tolerates its expected server
 * {@code frameGeneration} advance while strictly preserving session, epoch, output, and token
 * fencing.
 */
final class TrafficActionCoordinator {
    record TaskToken(
            long sessionId,
            long transportEpoch,
            long frameGeneration,
            long outputGeneration,
            long trafficActionToken,
            long encodingSwitchGeneration,
            OperationType operationType) {

        TaskToken(long sessionId, long transportEpoch, long frameGeneration,
                  long outputGeneration, long trafficActionToken, long encodingSwitchGeneration) {
            this(sessionId, transportEpoch, frameGeneration, outputGeneration,
                    trafficActionToken, encodingSwitchGeneration, OperationType.TRAFFIC_ACTION);
        }

        OperationIdentity toOperationIdentity() {
            return OperationIdentity.of(sessionId, transportEpoch, frameGeneration, 0L,
                    outputGeneration, trafficActionToken, operationType);
        }
    }

    private TaskToken activeToken;
    private long encodingSwitchGeneration;

    boolean canBegin(boolean paused) { return !paused && !hasActiveAction(); }

    static int requestBudget(ApplePushStatus push, int requestFps, SessionMetrics.Sample sample) {
        return push.isApplePush() ? Math.max(1, Math.round(sample.receiveFps())) : requestFps;
    }

    synchronized TaskToken encodingAction(long token, long logical, long epoch) {
        return activeToken != null && activeToken.operationType() == OperationType.ENCODING_SWITCH
                && activeToken.trafficActionToken() == token && owns(activeToken, logical, epoch) ? activeToken : null;
    }

    static TrafficControlStatus displayedStatus(TrafficControlStatus base, State pause, SessionFrameRates rates) {
        if (pause != null) return base.withState(pause);
        if (base.state() == State.VERIFYING) return base.withState(State.PAUSED_BY_REMOTE_CONTROL);
        if (rates.verifying()) return base.withState(State.VERIFYING_RATE);
        return rates.controlLimited() ? base.withState(State.CONTROL_LIMIT_REACHED) : base;
    }

    static State controlHold(State pause, SessionFrameRates rates) {
        if (pause != null) return pause;
        return rates.verifying() ? State.VERIFYING_RATE : null;
    }

    static State pauseReason(boolean connected, boolean reconnecting, boolean visible, boolean outputChanging,
                            boolean remoteChanging, FrameSyncState sync, FrameRecoveryStatus recovery) {
        if (connected && (!visible || outputChanging)) return State.PAUSED_BY_OUTPUT;
        if (remoteChanging) return State.PAUSED_BY_REMOTE_CONTROL;
        return shouldPauseAutoTraffic(connected, reconnecting, false, sync, recovery) ? State.PAUSED_BY_RECOVERY : null;
    }

    static boolean requestApplePush(io.github.externalvnc.common.TrafficAction action,
                                    io.github.externalvnc.common.SessionMetrics.Sample sample, boolean authorized,
                                    java.util.function.Predicate<io.github.externalvnc.common.TrafficExperiment> verified,
                                    io.github.externalvnc.domain.RemoteSession session) {
        long baseline = sample.elapsedNs() > 0 ? (long) (sample.rxBytes() * 1e9 / sample.elapsedNs()) : 0;
        return switch (action.applePushCommand()) {
            case THROTTLED_PUSH -> verified.test(io.github.externalvnc.common.TrafficExperiment.APPLE_INTERVAL)
                    && session.requestApplePushThrottle(action.applePushIntervalMs(), authorized,
                            baseline, sample.receiveFps());
            case REQUEST_PACED -> verified.test(io.github.externalvnc.common.TrafficExperiment.APPLE_REQUEST_PACING)
                    && session.requestAppleRequestPaced(authorized, baseline, sample.receiveFps());
            case REGION, NONE -> false;
        };
    }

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
        return beginAction(sessionId, transportEpoch, frameGeneration, outputGeneration,
                trafficActionToken,
                isEncodingSwitch ? OperationType.ENCODING_SWITCH : OperationType.TRAFFIC_ACTION);
    }

    synchronized TaskToken beginAction(long sessionId,
                                       long transportEpoch,
                                       long frameGeneration,
                                       long outputGeneration,
                                       long trafficActionToken,
                                       OperationType operationType) {
        OperationType type = operationType == null ? OperationType.TRAFFIC_ACTION : operationType;
        if (type == OperationType.ENCODING_SWITCH) encodingSwitchGeneration++;
        activeToken = new TaskToken(sessionId, transportEpoch, frameGeneration, outputGeneration,
                trafficActionToken, encodingSwitchGeneration, type);
        return activeToken;
    }

    /**
     * Validates the relevant dimensions for each operation. SetDisplay may advance remote geometry.
     * Apple Push is scoped to the transport. Encoding verifies pixels from the same remote layout.
     * Other operations include the local output binding.
     */
    synchronized boolean matchesCurrent(TaskToken token,
                                        long sessionId,
                                        long transportEpoch,
                                        long frameGeneration,
                                        long outputGeneration) {
        if (!owns(token, sessionId, transportEpoch)) return false;
        return switch (token.operationType()) {
            case ENCODING_SWITCH -> token.frameGeneration() == frameGeneration;
            case APPLE_PUSH_CHANGE -> true;
            case DISPLAY_SCOPE_SWITCH -> frameGeneration >= token.frameGeneration();
            default -> token.toOperationIdentity().matchesFull(sessionId, transportEpoch, frameGeneration, outputGeneration);
        };
    }

    synchronized boolean owns(TaskToken token, long sessionId, long transportEpoch) {
        return token != null && token.equals(activeToken) && token.sessionId() == sessionId
                && token.transportEpoch() == transportEpoch;
    }

    synchronized TaskToken activeToken() {
        return activeToken;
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
