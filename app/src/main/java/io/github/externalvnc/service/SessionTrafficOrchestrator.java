package io.github.externalvnc.service;

import io.github.externalvnc.common.DisplayScopeStatus;
import io.github.externalvnc.common.EncodingCapabilities;
import io.github.externalvnc.common.EncodingMode;
import io.github.externalvnc.common.EncodingStatistics;
import io.github.externalvnc.common.EncodingSwitchEvent;
import io.github.externalvnc.common.FramePipelineProgress;
import io.github.externalvnc.common.FrameRecoveryStatus;
import io.github.externalvnc.common.FrameSyncState;
import io.github.externalvnc.common.LogLevel;
import io.github.externalvnc.common.OperationIdentity.OperationType;
import io.github.externalvnc.common.QualityMode;
import io.github.externalvnc.common.QualitySettings;
import io.github.externalvnc.common.RemoteDisplay;
import io.github.externalvnc.common.SessionMetrics;
import io.github.externalvnc.common.TrafficAction;
import io.github.externalvnc.common.TrafficControlMode;
import io.github.externalvnc.common.TrafficControlPreferences;
import io.github.externalvnc.common.TrafficControlStatus;
import io.github.externalvnc.common.TrafficEstimate;
import io.github.externalvnc.common.TransportProgress;
import io.github.externalvnc.domain.AdaptiveQualityController.Reason;
import io.github.externalvnc.domain.AdaptiveQualityController.Stage;
import io.github.externalvnc.domain.AdaptiveTrafficController;
import io.github.externalvnc.domain.DisplayScopeController;
import io.github.externalvnc.domain.RemoteSession;
import io.github.externalvnc.domain.TrafficEstimator;
import java.util.Locale;

/**
 * Single explicit owner of per-transport adaptive traffic control runtime state, action
 * verification, preemption, and quality-stage tracking inside {@link SessionService} (FR-08, FR-11).
 *
 * <p>All methods are invoked on the serialized UI dispatcher of {@link SessionService}.</p>
 */
final class SessionTrafficOrchestrator {

    enum PreemptionCause {
        FRAME_RECOVERY,
        MANUAL_REFRESH,
        USER_DISPLAY_SWITCH,
        USER_QUALITY_CHANGED,
        USER_DISABLED_EXPERIMENTAL_SWITCH,
        USER_DISABLED_EXPERIMENTAL_PUSH,
        FRAME_GENERATION_CHANGED
    }

    interface Host {
        void applyTargetFps(int fps, Reason reason);
        boolean selectAutoAppleDisplay(Long id);
        void log(LogLevel level, String category, String message);
        void notifyTransport();
    }

    private final TrafficActionCoordinator coordinator = new TrafficActionCoordinator();
    private final Host host;
    private AdaptiveTrafficController controller;
    private TrafficActionCoordinator.TaskToken activeToken;
    private boolean appleIntervalRejected;
    private boolean appleRequestPacedRejected;
    private volatile TrafficControlMode.ApplePushStatus applePushStatus =
            TrafficControlMode.ApplePushStatus.standardRfb();
    private volatile TrafficControlStatus trafficControlStatus = TrafficControlStatus.initial();
    private Stage qualityStage = Stage.UNKNOWN;
    private Reason lastAdjustment = Reason.NONE;
    private int previousFps;
    private long sampledWindow;

    SessionTrafficOrchestrator(Host host) {
        this.host = host;
    }

    Stage qualityStage() { return qualityStage; }
    Reason lastAdjustment() { return lastAdjustment; }
    int previousFps() { return previousFps; }
    TrafficControlMode.ApplePushStatus applePushStatus() { return applePushStatus; }

    TrafficControlStatus status(boolean pausedByRecovery) {
        TrafficControlStatus base = controller != null
                ? controller.status(pausedByRecovery)
                : trafficControlStatus.withPausedByRecovery(pausedByRecovery);
        TrafficControlMode.ApplePushStatus livePush = applePushStatus;
        if (livePush != null && !livePush.equals(base.applePush())) {
            return new TrafficControlStatus(
                    base.state(), base.pressure(), livePush, base.displayScope(),
                    base.lastAction(), base.softBudgetMbPerMin(), base.softBudgetExceededUnreachable(),
                    base.autoEncodingEnabled(), base.weakNetSingleDisplayEnabled(),
                    base.experimentalApplePushEnabled(), base.experimentalEncodingSwitchEnabled(),
                    base.serverLimitsFurtherOptimization());
        }
        return base;
    }

    void reset(QualitySettings quality, int targetFps, TrafficControlPreferences prefs,
               boolean serverPush, int frameWidth, int frameHeight,
               long completedWindows, boolean skipNextWindow) {
        TrafficControlPreferences tcPrefs = prefs == null ? TrafficControlPreferences.defaults() : prefs;
        controller = new AdaptiveTrafficController(quality, targetFps, tcPrefs);
        coordinator.resetForNewTransport();
        activeToken = null;
        appleIntervalRejected = false;
        appleRequestPacedRejected = false;
        applePushStatus = serverPush
                ? TrafficControlMode.ApplePushStatus.defaultPush(frameWidth, frameHeight)
                : TrafficControlMode.ApplePushStatus.standardRfb();
        trafficControlStatus = controller.status(false);
        qualityStage = quality.fixedFps() == 0 ? Stage.WARMING_UP : Stage.FIXED;
        lastAdjustment = Reason.NONE;
        previousFps = targetFps;
        sampledWindow = skipNextWindow ? completedWindows + 1L : completedWindows;
    }

    void recordAdjustment(QualityMode mode, int previous, int currentFps, Reason reason) {
        previousFps = previous;
        lastAdjustment = reason;
        host.log(LogLevel.INFO, "QUALITY", "Mode=" + mode
                + " previous=" + previous + " target=" + currentFps + " reason=" + reason);
    }

    void beginSyncAwareControlTransient(long nowNs) {
        if (controller != null) {
            controller.beginSyncAwareControlTransient(nowNs);
        }
    }

    void onTransientFrameSynced(long nowNs) {
        if (controller != null) {
            controller.onTransientFrameSynced(nowNs);
        }
    }

    void updatePreferences(TrafficControlPreferences previous, TrafficControlPreferences normalized,
                           boolean connected, boolean serverPush, long nowNs, RemoteSession session) {
        if (controller != null) {
            controller.updatePreferences(normalized);
        }
        // RT-24: Toggling experimental features OFF immediately cancels any active in-flight task!
        if (previous != null && previous.experimentalApplePushControl()
                && !normalized.experimentalApplePushControl()
                && connected) {
            if (activeToken != null && activeToken.operationType() == OperationType.APPLE_PUSH_CHANGE) {
                preempt(PreemptionCause.USER_DISABLED_EXPERIMENTAL_PUSH,
                        "user_disabled_experimental_push", nowNs, true, serverPush, session);
            } else {
                session.rollbackApplePush("user_disabled_experimental_push");
            }
        }
        if (previous != null && previous.experimentalRuntimeEncodingSwitch()
                && !normalized.experimentalRuntimeEncodingSwitch()
                && connected) {
            if (activeToken != null && activeToken.operationType() == OperationType.ENCODING_SWITCH) {
                preempt(PreemptionCause.USER_DISABLED_EXPERIMENTAL_SWITCH,
                        "user_disabled_experimental_encoding_switch", nowNs, true, serverPush, session);
            } else {
                session.cancelRuntimeEncodingSwitch("user_disabled_experimental_encoding_switch");
            }
        }
    }

    void preempt(PreemptionCause cause, String detail, long nowNs,
                 boolean connected, boolean serverPush, RemoteSession session) {
        TrafficActionCoordinator.TaskToken cleared = coordinator.clearActive();
        activeToken = null;
        if (controller != null) {
            controller.cancelPendingForPreemption(detail, nowNs);
            trafficControlStatus = controller.status(cause == PreemptionCause.FRAME_RECOVERY);
        }
        if (cleared != null) {
            host.log(LogLevel.INFO, "TRAFFIC_CONTROL",
                    "action=PREEMPTED cause=" + cause + " detail=" + detail
                            + " token=" + cleared.trafficActionToken());
            if (connected && (cleared.operationType() == OperationType.ENCODING_SWITCH
                    || cause == PreemptionCause.USER_DISABLED_EXPERIMENTAL_SWITCH)) {
                session.cancelRuntimeEncodingSwitch(detail);
            }
        }
        boolean rollbackPush = cause == PreemptionCause.FRAME_RECOVERY
                || cause == PreemptionCause.MANUAL_REFRESH
                || cause == PreemptionCause.USER_DISABLED_EXPERIMENTAL_PUSH;
        if (connected && serverPush
                && applePushStatus != null
                && (applePushStatus.mode() != TrafficControlMode.PushMode.DEFAULT_PUSH
                || applePushStatus.isTransitionInFlight())
                && rollbackPush) {
            session.rollbackApplePush(detail);
        }
    }

    void onFrameGenerationChanged(long nowNs, boolean connected, boolean serverPush, RemoteSession session) {
        if (activeToken != null && activeToken.operationType() == OperationType.ENCODING_SWITCH) {
            preempt(PreemptionCause.FRAME_GENERATION_CHANGED,
                    "FRAME_GENERATION_CHANGED", nowNs, connected, serverPush, session);
        }
    }

    void onApplePushStatusChanged(TrafficControlMode.ApplePushStatus status) {
        if (status != null) {
            applePushStatus = status;
            if (trafficControlStatus != null) {
                trafficControlStatus = new TrafficControlStatus(
                        trafficControlStatus.state(),
                        trafficControlStatus.pressure(),
                        status,
                        trafficControlStatus.displayScope(),
                        trafficControlStatus.lastAction(),
                        trafficControlStatus.softBudgetMbPerMin(),
                        trafficControlStatus.softBudgetExceededUnreachable(),
                        trafficControlStatus.autoEncodingEnabled(),
                        trafficControlStatus.weakNetSingleDisplayEnabled(),
                        trafficControlStatus.experimentalApplePushEnabled(),
                        trafficControlStatus.experimentalEncodingSwitchEnabled(),
                        trafficControlStatus.serverLimitsFurtherOptimization());
            }
        }
    }

    void onEncodingSwitchEvent(EncodingSwitchEvent event, long logicalId, long epoch,
                               long frameGeneration, long outputGeneration, long nowNs) {
        if (event == null || controller == null) return;
        if (activeToken == null
                || activeToken.trafficActionToken() != event.switchToken()
                || !coordinator.matchesCurrent(activeToken,
                        logicalId, epoch, frameGeneration, outputGeneration)) {
            return; // Stale callback fenced by 6-tuple task identity token.
        }
        switch (event.phase()) {
            case EFFECTIVE -> {
                if (event.effective()) {
                    controller.recordActionOutcome(event.switchToken(),
                            TrafficAction.Result.EFFECTIVE, event.reason().name(), nowNs);
                    activeToken = null;
                    coordinator.clearActive();
                }
            }
            case FAILED -> {
                TrafficAction.Result outcome = event.serverIgnored()
                        ? TrafficAction.Result.UNSUPPORTED
                        : isSendFailureReason(event.reason())
                        ? TrafficAction.Result.FAILED
                        : TrafficAction.Result.ROLLED_BACK;
                controller.recordActionOutcome(event.switchToken(), outcome,
                        event.reason().name(), nowNs);
                activeToken = null;
                coordinator.clearActive();
            }
            case CANCELLED -> {
                controller.recordActionOutcome(event.switchToken(),
                        TrafficAction.Result.CANCELLED, event.reason().name(), nowNs);
                activeToken = null;
                coordinator.clearActive();
            }
            case REQUESTED, WAITING_SAFE_BOUNDARY, QUEUED, SENDING,
                    WAITING_TARGET_PIXELS, WAITING_FRAME_APPLY,
                    ROLLING_BACK, ROLLBACK_VERIFYING -> {
                // In-flight transitions keep verifying state active until terminal outcome.
            }
        }
        trafficControlStatus = controller.status(false);
        host.notifyTransport();
    }

    void onDisplayScopeConfirmed(DisplayScopeStatus ds, long logicalId, long epoch,
                                 long frameGeneration, long outputGeneration, long nowNs) {
        if (controller != null && activeToken != null
                && activeToken.operationType() == OperationType.DISPLAY_SCOPE_SWITCH
                && coordinator.matchesCurrent(activeToken,
                        logicalId, epoch, frameGeneration, outputGeneration)) {
            controller.recordActionOutcome(activeToken.trafficActionToken(),
                    TrafficAction.Result.EFFECTIVE,
                    String.format(Locale.ROOT, "areaReducedPct=%.1f", ds.areaReductionPercent()),
                    nowNs);
            activeToken = null;
            coordinator.clearActive();
        }
    }

    void evaluateWindow(long nowNs, long logicalId, long epoch, long frameGeneration,
                        long outputGeneration, boolean connected, boolean manualReconnect,
                        boolean outputSwitching, FrameSyncState sync,
                        FrameRecoveryStatus recoveryStatus, SessionMetrics metrics,
                        FramePipelineProgress pipeline, TransportProgress progress,
                        TrafficEstimator trafficEstimator, DisplayScopeController displayScope,
                        EncodingCapabilities encodingCapabilities, EncodingMode runtimeEncodingMode,
                        int targetFps, TrafficControlPreferences prefs, RemoteSession session) {
        if (controller == null) return;
        long window = metrics.completedWindows();
        if (window <= sampledWindow) return;
        sampledWindow = window;

        SessionMetrics.Sample pressureSample = metrics.snapshot(true);
        SessionMetrics.Sample trafficSample = metrics.snapshot(false);
        EncodingStatistics encStats = metrics.encodingSnapshot(false);
        FramePipelineProgress.Snapshot pipeSnap = pipeline.snapshot(nowNs);
        TrafficEstimate traffic = trafficEstimator.estimate(true, epoch, trafficSample,
                metrics.totalRfbRxBytes(), metrics.totalRfbTxBytes());
        boolean pausedByRecovery = TrafficActionCoordinator.shouldPauseAutoTraffic(
                connected, manualReconnect, outputSwitching, sync, recoveryStatus);

        if (!pausedByRecovery) {
            verifyInFlightTransitions(nowNs, pressureSample, displayScope, session);
        }

        RemoteDisplay candidateDisplay = displayScope.pickAutoTargetDisplay();
        AdaptiveTrafficController.Evaluation eval = controller.evaluate(
                pressureSample,
                encStats,
                progress,
                pipeSnap,
                traffic,
                applePushStatus,
                appleIntervalRejected,
                appleRequestPacedRejected,
                displayScope.status(),
                candidateDisplay == null ? null : candidateDisplay.id,
                encodingCapabilities,
                runtimeEncodingMode,
                targetFps,
                pausedByRecovery,
                nowNs);

        trafficControlStatus = eval.status();
        var decision = eval.fpsDecision();
        qualityStage = decision.stage();
        if (targetFps != decision.fps()) {
            host.applyTargetFps(decision.fps(), decision.reason());
        }
        if (eval.additionalAction().isActionable() && !pausedByRecovery) {
            executeTrafficAction(eval.additionalAction(), pressureSample, nowNs,
                    logicalId, epoch, frameGeneration, outputGeneration, targetFps, prefs, session);
        }
    }

    private void verifyInFlightTransitions(long nowNs, SessionMetrics.Sample sample,
                                           DisplayScopeController displayScope, RemoteSession session) {
        long observedBps = sample.elapsedNs() > 0L
                ? (long) (sample.rxBytes() * 1_000_000_000.0 / sample.elapsedNs()) : 0L;
        if (applePushStatus != null && applePushStatus.isTransitionInFlight()) {
            TrafficControlMode.ApplePushStatus nextPush =
                    session.evaluateApplePushVerification(observedBps, sample.receiveFps(), sample.received());
            applePushStatus = nextPush;
            if (!nextPush.isTransitionInFlight() && activeToken != null
                    && activeToken.operationType() == OperationType.APPLE_PUSH_CHANGE) {
                switch (nextPush.phase()) {
                    case EFFECTIVE -> {
                        controller.recordActionOutcome(activeToken.trafficActionToken(),
                                TrafficAction.Result.EFFECTIVE, nextPush.mode().name(), nowNs);
                        activeToken = null;
                        coordinator.clearActive();
                    }
                    case UNSUPPORTED -> {
                        TrafficAction last = controller.status(false).lastAction();
                        if (last.applePushCommand() == TrafficAction.ApplePushCommand.THROTTLED_PUSH) {
                            appleIntervalRejected = true;
                        } else if (last.applePushCommand() == TrafficAction.ApplePushCommand.REQUEST_PACED) {
                            appleRequestPacedRejected = true;
                        }
                        controller.recordActionOutcome(activeToken.trafficActionToken(),
                                TrafficAction.Result.UNSUPPORTED, nextPush.detail(), nowNs);
                        activeToken = null;
                        coordinator.clearActive();
                    }
                    case INCONCLUSIVE -> {
                        controller.recordActionOutcome(activeToken.trafficActionToken(),
                                TrafficAction.Result.ROLLED_BACK, nextPush.detail(), nowNs);
                        activeToken = null;
                        coordinator.clearActive();
                    }
                    case FAILED, IDLE -> {
                        controller.recordActionOutcome(activeToken.trafficActionToken(),
                                TrafficAction.Result.FAILED, nextPush.detail(), nowNs);
                        activeToken = null;
                        coordinator.clearActive();
                    }
                    case REQUESTED, WAITING_SEND, WAITING_VERIFY, ROLLING_BACK -> { }
                }
            }
        }
        DisplayScopeController.VerifyResult dsResult = displayScope.evaluateVerification(nowNs);
        if (dsResult == DisplayScopeController.VerifyResult.IGNORED_BY_SERVER && activeToken != null) {
            controller.recordActionOutcome(activeToken.trafficActionToken(),
                    TrafficAction.Result.UNSUPPORTED, "server_ignored_set_display", nowNs);
            activeToken = null;
            coordinator.clearActive();
        }
    }

    private void executeTrafficAction(TrafficAction action, SessionMetrics.Sample sample, long nowNs,
                                      long logicalId, long epoch, long frameGeneration,
                                      long outputGeneration, int currentTargetFps,
                                      TrafficControlPreferences prefs, RemoteSession session) {
        host.log(LogLevel.INFO, "TRAFFIC_CONTROL",
                "action=" + action.kind() + " token=" + action.token() + " detail=" + action.detail());
        long baselineBps = sample.elapsedNs() > 0L
                ? (long) (sample.rxBytes() * 1_000_000_000.0 / sample.elapsedNs()) : 0L;
        switch (action.kind()) {
            case ADJUST_FPS -> {
                if (action.toFps() > 0 && action.toFps() != currentTargetFps) {
                    host.applyTargetFps(action.toFps(), Reason.RECEIVE_DECODE_PRESSURE);
                }
                controller.recordActionOutcome(action.token(), TrafficAction.Result.EFFECTIVE,
                        action.detail(), nowNs);
            }
            case ADJUST_APPLE_PUSH -> {
                boolean authorized = prefs != null && prefs.experimentalApplePushControl();
                boolean started = switch (action.applePushCommand()) {
                    case THROTTLED_PUSH -> session.requestApplePushThrottle(
                            action.applePushIntervalMs(), authorized, baselineBps, sample.receiveFps());
                    case REQUEST_PACED -> session.requestAppleRequestPaced(
                            authorized, baselineBps, sample.receiveFps());
                    case REGION, NONE -> false;
                };
                if (started) {
                    applePushStatus = session.applePushStatus();
                    activeToken = coordinator.beginAction(logicalId, epoch,
                            frameGeneration, outputGeneration, action.token(),
                            OperationType.APPLE_PUSH_CHANGE);
                    controller.recordActionOutcome(action.token(), TrafficAction.Result.VERIFYING,
                            action.detail(), nowNs);
                } else {
                    controller.recordActionOutcome(action.token(), TrafficAction.Result.UNSUPPORTED,
                            "push_request_rejected", nowNs);
                }
            }
            case SWITCH_DISPLAY_SCOPE -> {
                if (action.displayId() != null && host.selectAutoAppleDisplay(action.displayId())) {
                    activeToken = coordinator.beginAction(logicalId, epoch,
                            frameGeneration, outputGeneration, action.token(),
                            OperationType.DISPLAY_SCOPE_SWITCH);
                    controller.beginSyncAwareControlTransient(nowNs);
                    controller.recordActionOutcome(action.token(), TrafficAction.Result.VERIFYING,
                            action.detail(), nowNs);
                } else {
                    controller.recordActionOutcome(action.token(), TrafficAction.Result.UNSUPPORTED,
                            "display_switch_failed", nowNs);
                }
            }
            case SWITCH_ENCODING -> {
                if (!startRuntimeEncodingSwitch(action.targetEncoding(), action.token(), nowNs,
                        logicalId, epoch, frameGeneration, outputGeneration, prefs, session)) {
                    controller.recordActionOutcome(action.token(), TrafficAction.Result.UNSUPPORTED,
                            "runtime_encoding_switch_unavailable", nowNs);
                }
            }
            case SOFT_BUDGET_UNREACHABLE, SUGGEST_LOWER_RESOLUTION, REVERT_LAST, NONE -> { }
        }
        trafficControlStatus = controller.status(false);
    }

    private boolean startRuntimeEncodingSwitch(EncodingMode target, long actionToken, long nowNs,
                                               long logicalId, long epoch, long frameGeneration,
                                               long outputGeneration, TrafficControlPreferences prefs,
                                               RemoteSession session) {
        boolean authorized = prefs != null && prefs.experimentalRuntimeEncodingSwitch();
        if (!authorized || target == null) return false;
        if (!session.requestRuntimeEncodingSwitch(target, true, actionToken)) return false;
        activeToken = coordinator.beginAction(logicalId, epoch,
                frameGeneration, outputGeneration, actionToken,
                OperationType.ENCODING_SWITCH);
        controller.beginSyncAwareControlTransient(nowNs);
        controller.recordActionOutcome(actionToken, TrafficAction.Result.VERIFYING,
                "encoding_switch:" + target.name(), nowNs);
        return true;
    }

    private static boolean isSendFailureReason(EncodingSwitchEvent.Reason reason) {
        return reason == EncodingSwitchEvent.Reason.SEND_REJECTED
                || reason == EncodingSwitchEvent.Reason.BOUNDARY_TIMEOUT
                || reason == EncodingSwitchEvent.Reason.QUEUE_TIMEOUT
                || reason == EncodingSwitchEvent.Reason.SEND_TIMEOUT
                || reason == EncodingSwitchEvent.Reason.SEND_FAILED;
    }
}
