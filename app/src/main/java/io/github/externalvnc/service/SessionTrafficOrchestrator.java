package io.github.externalvnc.service;

import io.github.externalvnc.common.DisplayScopeStatus;
import io.github.externalvnc.common.EncodingCapabilities;
import io.github.externalvnc.common.EncodingMode;
import io.github.externalvnc.common.EncodingStatistics;
import io.github.externalvnc.common.EncodingSwitchEvent;
import io.github.externalvnc.common.FramePipelineProgress;
import io.github.externalvnc.common.FramePerformance.Bottleneck;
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
import io.github.externalvnc.common.TrafficExperiment;
import io.github.externalvnc.common.TransportProgress;
import io.github.externalvnc.domain.AdaptiveQualityController.Reason;
import io.github.externalvnc.domain.AdaptiveQualityController.Stage;
import io.github.externalvnc.domain.AdaptiveFrameRate.Adjustment;
import io.github.externalvnc.domain.AdaptivePressurePolicy;
import io.github.externalvnc.domain.AdaptivePressurePolicy.Assessment;
import io.github.externalvnc.domain.AdaptiveTrafficController;
import io.github.externalvnc.domain.DisplayScopeController;
import io.github.externalvnc.domain.RemoteSession;
import io.github.externalvnc.domain.TrafficEstimator;
import java.util.Locale;
import java.util.List;
import java.util.function.Predicate;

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
        default SessionFrameRates.Limits measuredLimits(int requestBudget) { return null; }
        default boolean applyMeasuredRate(boolean local, Adjustment adjustment) { return false; }
        boolean selectAutoAppleDisplay(Long id);
        void log(LogLevel level, String category, String message);
        void notifyTransport();
    }

    private final TrafficActionCoordinator coordinator = new TrafficActionCoordinator();
    private final SessionFrameRates frameRates = new SessionFrameRates();
    private final Host host;
    private final Predicate<TrafficExperiment> experiments;
    private AdaptiveTrafficController controller;
    private boolean appleIntervalRejected;
    private boolean appleRequestPacedRejected;
    private volatile TrafficControlMode.ApplePushStatus applePushStatus =
            TrafficControlMode.ApplePushStatus.standardRfb();
    private Stage qualityStage = Stage.UNKNOWN;
    private Reason lastAdjustment = Reason.NONE;
    private int previousFps;
    private long sampledWindow;
    private boolean measuredRates;
    private Assessment assessment = new Assessment(List.of(Bottleneck.UNKNOWN), io.github.externalvnc.common.TrafficPressure.Level.NORMAL);

    SessionTrafficOrchestrator(Host host, Predicate<TrafficExperiment> experiments) {
        this.host = host;
        this.experiments = experiments;
    }

    boolean experimentAvailable(TrafficExperiment experiment) {
        return experiments.test(experiment);
    }

    void useMeasuredRates() { measuredRates = true; }

    int requestBudgetCap() { return controller == null ? 0 : controller.softBudgetFpsCap(); }

    boolean canAdjustRates(long now) { return controller != null && controller.canAdjustMeasuredFps(now); }

    private TrafficControlPreferences availablePreferences(TrafficControlPreferences prefs) {
        var chosen = prefs == null ? TrafficControlPreferences.defaults() : prefs;
        boolean runtimeEncoding = chosen.experimentalRuntimeEncodingSwitch()
                && experimentAvailable(TrafficExperiment.RUNTIME_ENCODING);
        boolean push = chosen.experimentalApplePushControl()
                && (experimentAvailable(TrafficExperiment.APPLE_INTERVAL)
                || experimentAvailable(TrafficExperiment.APPLE_REQUEST_PACING));
        return new TrafficControlPreferences(
                chosen.autoEncoding() && runtimeEncoding && experimentAvailable(TrafficExperiment.AUTOMATIC_ENCODING),
                chosen.weakNetSingleDisplay() && experimentAvailable(TrafficExperiment.AUTOMATIC_DISPLAY),
                chosen.softBudgetMbPerMin(), push, runtimeEncoding);
    }

    Stage qualityStage() { return qualityStage; }
    Reason lastAdjustment() { return lastAdjustment; }
    int previousFps() { return previousFps; }
    Assessment pressure() { return assessment; }
    TrafficControlMode.ApplePushStatus applePushStatus() { return applePushStatus; }

    TrafficControlStatus status(boolean pausedByRecovery) {
        TrafficControlStatus base = controller != null
                ? controller.status(pausedByRecovery)
                : TrafficControlStatus.initial().withPausedByRecovery(pausedByRecovery);
        TrafficControlMode.ApplePushStatus livePush = applePushStatus;
        if (!livePush.equals(base.applePush())) {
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
        TrafficControlPreferences tcPrefs = availablePreferences(prefs);
        frameRates.reset(quality, completedWindows);
        QualitySettings requestQuality = measuredRates ? quality.requestPolicy() : quality;
        if (skipNextWindow && controller != null) {
            controller.reconfigureQuality(requestQuality, targetFps);
        } else {
            controller = new AdaptiveTrafficController(requestQuality, targetFps, tcPrefs);
            if (measuredRates) controller.useMeasuredFpsControl();
            coordinator.resetForNewTransport();
            appleIntervalRejected = false;
            appleRequestPacedRejected = false;
            applePushStatus = serverPush
                    ? TrafficControlMode.ApplePushStatus.defaultPush(frameWidth, frameHeight)
                    : TrafficControlMode.ApplePushStatus.standardRfb();
        }
        qualityStage = requestQuality.fixedFps() == 0 ? Stage.WARMING_UP : Stage.FIXED;
        lastAdjustment = Reason.NONE;
        previousFps = targetFps;
        sampledWindow = skipNextWindow ? completedWindows + 1L : completedWindows;
        assessment = new Assessment(List.of(Bottleneck.UNKNOWN), io.github.externalvnc.common.TrafficPressure.Level.NORMAL);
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
            controller.updatePreferences(availablePreferences(normalized));
        }
        // Consent changes also cancel the active transport operation.
        if (previous == null || !connected) return;
        if (previous.experimentalApplePushControl() && !normalized.experimentalApplePushControl()) {
            if (ownsAction(OperationType.APPLE_PUSH_CHANGE)) {
                preempt(PreemptionCause.USER_DISABLED_EXPERIMENTAL_PUSH,
                        "user_disabled_experimental_push", nowNs, true, serverPush, session);
            } else {
                session.rollbackApplePush("user_disabled_experimental_push");
            }
        }
        if (previous.experimentalRuntimeEncodingSwitch() && !normalized.experimentalRuntimeEncodingSwitch()) {
            if (ownsAction(OperationType.ENCODING_SWITCH)) {
                preempt(PreemptionCause.USER_DISABLED_EXPERIMENTAL_SWITCH,
                        "user_disabled_experimental_encoding_switch", nowNs, true, serverPush, session);
            } else {
                session.cancelRuntimeEncodingSwitch("user_disabled_experimental_encoding_switch");
            }
        }
    }

    void preempt(PreemptionCause cause, String detail, long nowNs,
                 boolean connected, boolean serverPush, RemoteSession session) {
        var activeToken = coordinator.activeToken();
        OperationType activeType = activeToken == null ? null : activeToken.operationType();
        boolean retained = connected && (activeType == OperationType.ENCODING_SWITCH
                || activeType == OperationType.APPLE_PUSH_CHANGE
                || (activeType == OperationType.DISPLAY_SCOPE_SWITCH && cause != PreemptionCause.USER_DISPLAY_SWITCH));
        if (retained) {
            if (activeType == OperationType.ENCODING_SWITCH) {
                session.cancelRuntimeEncodingSwitch(activeToken.trafficActionToken(), detail);
            }
        } else {
            coordinator.clearActive();
            if (controller != null) controller.cancelPendingForPreemption(detail, nowNs);
        }
        if (connected && serverPush && shouldRollbackPush(cause)) session.rollbackApplePush(detail);
    }

    private boolean shouldRollbackPush(PreemptionCause cause) {
        boolean rollbackPush = switch (cause) {
            case FRAME_RECOVERY, MANUAL_REFRESH, USER_DISABLED_EXPERIMENTAL_PUSH,
                    USER_DISPLAY_SWITCH, FRAME_GENERATION_CHANGED -> true;
            default -> false;
        };
        return rollbackPush && (applePushStatus.mode() != TrafficControlMode.PushMode.DEFAULT_PUSH
                || applePushStatus.isTransitionInFlight());
    }

    void onFrameGenerationChanged(long nowNs, boolean connected, boolean serverPush, RemoteSession session) {
        if (ownsAction(OperationType.ENCODING_SWITCH) || ownsAction(OperationType.APPLE_PUSH_CHANGE)) {
            preempt(PreemptionCause.FRAME_GENERATION_CHANGED,
                    "FRAME_GENERATION_CHANGED", nowNs, connected, serverPush, session);
        }
    }

    void onApplePushStatusChanged(TrafficControlMode.ApplePushStatus status, long nowNs) {
        if (status == null || status.revision() < applePushStatus.revision()) return;
        applePushStatus = status;
        if (ownsAction(OperationType.APPLE_PUSH_CHANGE) && !status.isTransitionInFlight()) {
            finishApplePush(status, nowNs);
        }
        host.notifyTransport();
    }

    private void finishApplePush(TrafficControlMode.ApplePushStatus status, long nowNs) {
        switch (status.phase()) {
            case EFFECTIVE -> finishAction(TrafficAction.Result.EFFECTIVE, status.mode().name(), nowNs);
            case UNSUPPORTED -> {
                rememberApplePushRejection(controller.status(false).lastAction().applePushCommand());
                finishAction(TrafficAction.Result.UNSUPPORTED, status.detail(), nowNs);
            }
            case CANCELLED -> finishAction(TrafficAction.Result.CANCELLED, status.detail(), nowNs);
            case ROLLBACK_UNCONFIRMED -> finishAction(TrafficAction.Result.UNCONFIRMED, status.detail(), nowNs);
            case INCONCLUSIVE -> finishAction(TrafficAction.Result.ROLLED_BACK, status.detail(), nowNs);
            default -> finishAction(TrafficAction.Result.FAILED, status.detail(), nowNs);
        }
    }

    void onEncodingSwitchEvent(EncodingSwitchEvent event, long logicalId, long epoch,
                               long frameGeneration, long nowNs) {
        if (event == null || !event.isTerminal() || controller == null) return;
        var activeToken = coordinator.activeToken();
        if (activeToken == null
                || activeToken.operationType() != OperationType.ENCODING_SWITCH
                || activeToken.trafficActionToken() != event.switchToken()
                || !coordinator.owns(activeToken, logicalId, epoch)) return;
        TrafficAction.Result result = switch (event.phase()) {
            case EFFECTIVE -> event.effective() && activeToken.frameGeneration() == frameGeneration
                    ? TrafficAction.Result.EFFECTIVE : TrafficAction.Result.UNCONFIRMED;
            case CANCELLED -> TrafficAction.Result.CANCELLED;
            case ROLLBACK_UNCONFIRMED -> TrafficAction.Result.UNCONFIRMED;
            default -> TrafficAction.Result.FAILED;
        };
        finishAction(result, event.reason().name(), nowNs);
        host.notifyTransport();
    }

    private void finishAction(TrafficAction.Result result, String detail, long nowNs) {
        var completed = coordinator.clearActive();
        controller.recordActionOutcome(completed.trafficActionToken(), result, detail, nowNs);
    }

    private boolean ownsAction(OperationType type) {
        var token = coordinator.activeToken();
        return token != null && token.operationType() == type;
    }

    void onDisplayScopeConfirmed(DisplayScopeStatus ds, long logicalId, long epoch,
                                 long frameGeneration, long outputGeneration, long nowNs) {
        var activeToken = coordinator.activeToken();
        if (controller != null && activeToken != null
                && activeToken.operationType() == OperationType.DISPLAY_SCOPE_SWITCH
                && coordinator.matchesCurrent(activeToken,
                        logicalId, epoch, frameGeneration, outputGeneration)) {
            finishAction(TrafficAction.Result.EFFECTIVE,
                    String.format(Locale.ROOT, "areaReducedPct=%.1f", ds.areaReductionPercent()), nowNs);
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
        var window = metrics.controlWindowAfter(sampledWindow);
        if (window == null) return;
        sampledWindow = window.number();

        SessionMetrics.Sample pressureSample = window.rates();
        SessionMetrics.Sample trafficSample = metrics.snapshot(false);
        EncodingStatistics encStats = metrics.encodingSnapshot(false);
        FramePipelineProgress.Snapshot pipeSnap = pipeline.snapshot(nowNs);
        TrafficEstimate traffic = trafficEstimator.estimate(true, epoch, trafficSample,
                metrics.totalRfbRxBytes(), metrics.totalRfbTxBytes());
        boolean pausedByRecovery = TrafficActionCoordinator.shouldPauseAutoTraffic(
                connected, manualReconnect, outputSwitching, sync, recoveryStatus);
        boolean verifyingRate = frameRates.verifying();

        // Output/recovery pauses new adjustments while existing wire deadlines still run.
        verifyInFlightTransitions(nowNs, pressureSample, displayScope, session);

        RemoteDisplay candidateDisplay = displayScope.pickAutoTargetDisplay();
        AdaptiveTrafficController.Evaluation eval = controller.evaluate(
                pressureSample,
                encStats,
                progress,
                pipeSnap,
                traffic,
                applePushStatus,
                appleIntervalRejected || !experimentAvailable(TrafficExperiment.APPLE_INTERVAL),
                appleRequestPacedRejected || !experimentAvailable(TrafficExperiment.APPLE_REQUEST_PACING),
                displayScope.status(),
                candidateDisplay == null ? null : candidateDisplay.id,
                encodingCapabilities,
                runtimeEncodingMode,
                targetFps,
                pausedByRecovery || verifyingRate,
                nowNs);

        var decision = eval.fpsDecision();
        assessment = AdaptivePressurePolicy.assess(pressureSample, window.stages(), pipeSnap, eval.status().pressure());
        qualityStage = decision.stage();
        applyFpsIfChanged(targetFps, decision.fps(), decision.reason());
        if (eval.additionalAction().isActionable() && coordinator.canBegin(pausedByRecovery)) {
            executeTrafficAction(eval.additionalAction(), pressureSample, nowNs,
                    logicalId, epoch, frameGeneration, outputGeneration, targetFps, availablePreferences(prefs), session);
        } else {
            frameRates.afterTraffic(window, pipeSnap, assessment, nowNs, pausedByRecovery, canAdjustRates(nowNs),
                    host.measuredLimits(requestBudgetCap()), host::applyMeasuredRate);
        }
    }

    private void verifyInFlightTransitions(long nowNs, SessionMetrics.Sample sample,
                                           DisplayScopeController displayScope, RemoteSession session) {
        verifyApplePush(nowNs, sample, session);
        DisplayScopeController.VerifyResult dsResult = displayScope.evaluateVerification(nowNs);
        if (dsResult == DisplayScopeController.VerifyResult.IGNORED_BY_SERVER
                && ownsAction(OperationType.DISPLAY_SCOPE_SWITCH)) {
            finishAction(TrafficAction.Result.UNSUPPORTED, "server_ignored_set_display", nowNs);
        }
    }

    private void verifyApplePush(long nowNs, SessionMetrics.Sample sample, RemoteSession session) {
        boolean owned = ownsAction(OperationType.APPLE_PUSH_CHANGE);
        if (!owned && !applePushStatus.isTransitionInFlight()) return;
        TrafficControlMode.ApplePushStatus next = session.evaluateApplePushVerification(
                receivedBytesPerSecond(sample), sample.receiveFps(), sample.received());
        onApplePushStatusChanged(next, nowNs);
    }

    private void rememberApplePushRejection(TrafficAction.ApplePushCommand command) {
        if (command == TrafficAction.ApplePushCommand.THROTTLED_PUSH) appleIntervalRejected = true;
        else if (command == TrafficAction.ApplePushCommand.REQUEST_PACED) appleRequestPacedRejected = true;
    }

    private void executeTrafficAction(TrafficAction action, SessionMetrics.Sample sample, long nowNs,
                                      long logicalId, long epoch, long frameGeneration,
                                      long outputGeneration, int currentTargetFps,
                                      TrafficControlPreferences prefs, RemoteSession session) {
        host.log(LogLevel.INFO, "TRAFFIC_CONTROL",
                "action=" + action.kind() + " token=" + action.token() + " detail=" + action.detail());
        switch (action.kind()) {
            case ADJUST_FPS -> {
                applyFpsIfChanged(currentTargetFps, action.toFps(), Reason.RECEIVE_DECODE_PRESSURE);
                controller.recordActionOutcome(action.token(), TrafficAction.Result.EFFECTIVE,
                        action.detail(), nowNs);
            }
            case ADJUST_APPLE_PUSH -> {
                boolean started = requestApplePush(action, sample, prefs, session);
                if (started) {
                    coordinator.beginAction(logicalId, epoch,
                            frameGeneration, outputGeneration, action.token(),
                            OperationType.APPLE_PUSH_CHANGE);
                    controller.recordActionOutcome(action.token(), TrafficAction.Result.VERIFYING,
                            action.detail(), nowNs);
                    onApplePushStatusChanged(session.applePushStatus(), nowNs);
                } else {
                    controller.recordActionOutcome(action.token(), TrafficAction.Result.UNSUPPORTED,
                            "push_request_rejected", nowNs);
                }
            }
            case SWITCH_DISPLAY_SCOPE -> {
                if (action.displayId() != null && host.selectAutoAppleDisplay(action.displayId())) {
                    coordinator.beginAction(logicalId, epoch,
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
    }

    private void applyFpsIfChanged(int current, int next, Reason reason) {
        if (next > 0 && next != current) host.applyTargetFps(next, reason);
    }

    private static long receivedBytesPerSecond(SessionMetrics.Sample sample) {
        return sample.elapsedNs() > 0L ? (long) (sample.rxBytes() * 1_000_000_000.0 / sample.elapsedNs()) : 0L;
    }

    private boolean requestApplePush(TrafficAction action, SessionMetrics.Sample sample,
                                     TrafficControlPreferences prefs, RemoteSession session) {
        long baselineBps = receivedBytesPerSecond(sample);
        boolean authorized = prefs.experimentalApplePushControl();
        return switch (action.applePushCommand()) {
            case THROTTLED_PUSH -> experimentAvailable(TrafficExperiment.APPLE_INTERVAL)
                    && session.requestApplePushThrottle(action.applePushIntervalMs(), authorized,
                            baselineBps, sample.receiveFps());
            case REQUEST_PACED -> experimentAvailable(TrafficExperiment.APPLE_REQUEST_PACING)
                    && session.requestAppleRequestPaced(authorized, baselineBps, sample.receiveFps());
            case REGION, NONE -> false;
        };
    }

    private boolean startRuntimeEncodingSwitch(EncodingMode target, long actionToken, long nowNs,
                                               long logicalId, long epoch, long frameGeneration,
                                               long outputGeneration, TrafficControlPreferences prefs,
                                               RemoteSession session) {
        boolean authorized = prefs.experimentalRuntimeEncodingSwitch();
        if (!authorized || target == null) return false;
        coordinator.beginAction(logicalId, epoch, frameGeneration, outputGeneration,
                actionToken, OperationType.ENCODING_SWITCH);
        controller.recordActionOutcome(actionToken, TrafficAction.Result.VERIFYING,
                "encoding_switch:" + target.name(), nowNs);
        if (!session.requestAutomaticEncodingSwitch(target, actionToken)) {
            coordinator.clearActive();
            return false;
        }
        controller.beginSyncAwareControlTransient(nowNs);
        return true;
    }


}
