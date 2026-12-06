package io.github.externalvnc.domain;

import io.github.externalvnc.common.DisplayScopeStatus;
import io.github.externalvnc.common.EncodingCapabilities;
import io.github.externalvnc.common.EncodingMode;
import io.github.externalvnc.common.EncodingStatistics;
import io.github.externalvnc.common.FramePipelineProgress;
import io.github.externalvnc.common.QualitySettings;
import io.github.externalvnc.common.SessionMetrics;
import io.github.externalvnc.common.TrafficAction;
import io.github.externalvnc.common.TrafficAction.Kind;
import io.github.externalvnc.common.TrafficAction.Result;
import io.github.externalvnc.common.TrafficControlMode.ApplePushStatus;
import io.github.externalvnc.common.TrafficControlMode.PushMode;
import io.github.externalvnc.common.TrafficControlPreferences;
import io.github.externalvnc.common.TrafficControlStatus;
import io.github.externalvnc.common.TrafficControlStatus.State;
import io.github.externalvnc.common.TrafficEstimate;
import io.github.externalvnc.common.TrafficPressure;
import io.github.externalvnc.common.TransportProgress;

/**
 * Single unified runtime traffic and FPS decision engine (FR-01, FR-08, FR-09).
 *
 * <p>Delegates baseline FPS stepping to {@link AdaptiveQualityController} so when all v0.15.0
 * advanced toggles are OFF ({@link TrafficControlPreferences#defaults()}), runtime behavior is 100%
 * identical to v0.14.1 (NFR-03). Adds multi-dimensional pressure diagnosis, 2-window confirmed soft
 * traffic budget guidance with anti-oscillation {@code softBudgetFpsCap}, experimental Apple Push
 * control, server single-display narrowing, and runtime encoding switching under a single cooldown
 * and control-transient budget.
 */
public final class AdaptiveTrafficController {
    public record Evaluation(
            AdaptiveQualityController.Decision fpsDecision,
            TrafficAction additionalAction,
            TrafficControlStatus status) { }

    private QualitySettings qualitySettings;
    private AdaptiveQualityController fpsController;
    private final TrafficPressureEvaluator pressureEvaluator;
    private final TrafficAdjustmentBudget budget;
    private final SoftTrafficBudget softBudget = new SoftTrafficBudget();
    private final AdaptiveTrafficPolicy policy;

    private TrafficControlPreferences preferences;
    private State state = State.WARMING_UP;
    private TrafficPressure lastPressure = TrafficPressure.initial();
    private TrafficAction lastAction = TrafficAction.none();
    private ApplePushStatus lastApplePush = ApplePushStatus.standardRfb();
    private DisplayScopeStatus lastDisplayScope = DisplayScopeStatus.initial();
    private boolean softBudgetUnreachable;
    private boolean serverLimitsFurtherOptimization;
    private boolean verifyingAction;
    private boolean externallyMeasuredFps;

    public AdaptiveTrafficController(QualitySettings qualitySettings,
                                     int startFps,
                                     TrafficControlPreferences preferences) {
        this(qualitySettings, startFps, preferences,
                new TrafficPressureEvaluator(), new TrafficAdjustmentBudget(), new AdaptiveTrafficPolicy());
    }

    public AdaptiveTrafficController(QualitySettings qualitySettings,
                                     int startFps,
                                     TrafficControlPreferences preferences,
                                     TrafficPressureEvaluator pressureEvaluator,
                                     TrafficAdjustmentBudget budget,
                                     AdaptiveTrafficPolicy policy) {
        this.qualitySettings = qualitySettings;
        this.preferences = preferences == null ? TrafficControlPreferences.defaults() : preferences;
        this.fpsController = new AdaptiveQualityController(qualitySettings, startFps);
        this.pressureEvaluator = pressureEvaluator == null ? new TrafficPressureEvaluator() : pressureEvaluator;
        this.budget = budget == null ? new TrafficAdjustmentBudget() : budget;
        this.policy = policy == null ? new AdaptiveTrafficPolicy() : policy;
    }

    public synchronized void updatePreferences(TrafficControlPreferences next) {
        TrafficControlPreferences prev = preferences;
        preferences = next == null ? TrafficControlPreferences.defaults() : next;
        softBudget.invalidate();
        softBudget.resetRefusal();
        boolean budgetDisabled = !preferences.hasSoftBudget();
        boolean budgetRaised = prev.hasSoftBudget()
                && preferences.softBudgetMbPerMin() > prev.softBudgetMbPerMin();
        if (budgetDisabled || budgetRaised) {
            softBudgetUnreachable = false;
            softBudget.clear();
            fpsController.clearExternalFpsCap();
        }
    }

    public synchronized void reconfigureQuality(QualitySettings quality, int targetFps) {
        if (!quality.equals(qualitySettings)) softBudget.clear();
        else softBudget.invalidate();
        qualitySettings = quality;
        fpsController = new AdaptiveQualityController(quality, targetFps);
        fpsController.updateExternalFpsCap(softBudget.cap());
        if (verifyingAction && lastAction.kind() == Kind.ADJUST_FPS)
            recordActionOutcome(lastAction.token(), Result.CANCELLED, "rate_scope_changed", lastAction.timestampNs());
        if (!verifyingAction) state = State.WARMING_UP;
    }

    public synchronized int softBudgetFpsCap() {
        return softBudget.cap();
    }

    public synchronized void useMeasuredFpsControl() { externallyMeasuredFps = true; }

    public synchronized boolean canAdjustMeasuredFps(long nowNs) {
        return !budget.isInControlTransient(nowNs) && !verifyingAction && !lastApplePush.isTransitionInFlight()
                && !lastDisplayScope.verifying() && state != State.PAUSED_BY_RECOVERY && state != State.ADJUSTING;
    }

    public synchronized TrafficControlPreferences preferences() {
        return preferences;
    }

    public synchronized void beginControlTransient(long nowNs) {
        budget.beginControlTransient(nowNs);
        softBudget.pause();
    }

    public synchronized void beginControlTransient(long nowNs, long durationNs) {
        budget.beginControlTransient(nowNs, durationNs);
        softBudget.pause();
    }

    public synchronized void beginSyncAwareControlTransient(long nowNs) {
        budget.beginSyncAwareControlTransient(nowNs);
        softBudget.pause();
    }

    public synchronized void onTransientFrameSynced(long nowNs) {
        budget.onTransientFrameSynced(nowNs);
    }

    public synchronized void recordActionOutcome(long token, Result result, String detail, long nowNs) {
        if (token <= 0L || lastAction.token() != token) return;
        lastAction = lastAction.withResult(result, detail, nowNs);
        verifyingAction = lastAction.result() == Result.VERIFYING;
        state = switch (lastAction.result()) {
            case VERIFYING -> lastAction.kind() == Kind.ADJUST_FPS ? State.VERIFYING_RATE : State.VERIFYING;
            case CANCELLED -> State.STABLE;
            case NONE, PENDING -> state;
            default -> State.COOLDOWN;
        };
    }

    public synchronized void budgetApplied(long token, int appliedFps, long nowNs) {
        var action = softBudget.applied(token, appliedFps, nowNs);
        if (!action.isActionable()) return;
        lastAction = action;
        budget.recordNormalAction(nowNs);
        fpsController.applyExternalFpsCap(appliedFps, softBudget.cap(), nowNs);
        recordActionOutcome(token, Result.VERIFYING, action.detail(), nowNs);
    }

    public synchronized void budgetRejected(long token, long nowNs) {
        lastAction = softBudget.rejected(token, nowNs, lastAction);
    }

    public synchronized void budgetOutcome(long token, Result result, String detail, int effectiveFps, long nowNs) {
        if (token > 0 && token == lastAction.token() && effectiveFps >= lastAction.fromFps()) {
            softBudget.rolledBack();
            fpsController.updateExternalFpsCap(softBudget.cap());
        }
        recordActionOutcome(token, result, detail, nowNs);
    }

    public synchronized void cancelPendingForPreemption(String reason, long nowNs) {
        if (lastAction.result() == Result.PENDING || lastAction.result() == Result.VERIFYING) {
            lastAction = lastAction.withResult(Result.CANCELLED, reason, nowNs);
        }
        verifyingAction = false;
        softBudget.invalidate();
        softBudget.resetRefusal();
        softBudget.pause();
        state = State.PAUSED_BY_RECOVERY;
    }

    public synchronized Evaluation evaluate(SessionMetrics.Sample sample,
                                            EncodingStatistics encodingStats,
                                            TransportProgress transportProgress,
                                            FramePipelineProgress.Snapshot pipeline,
                                            TrafficEstimate traffic,
                                            ApplePushStatus applePush,
                                            boolean appleIntervalRejected,
                                            boolean appleRequestPacedRejected,
                                            DisplayScopeStatus displayScope,
                                            Long candidateSingleDisplayId,
                                            EncodingCapabilities encodingCapabilities,
                                            EncodingMode currentEncodingMode,
                                            int currentTargetFps,
                                            boolean pausedByRecovery,
                                            long nowNs) {
        var pressure = pressureEvaluator.evaluate(sample, encodingStats, transportProgress, pipeline, currentTargetFps, nowNs);
        return evaluateAssessed(sample, encodingStats, transportProgress, traffic, applePush, appleIntervalRejected,
                appleRequestPacedRejected, displayScope, candidateSingleDisplayId, encodingCapabilities,
                currentEncodingMode, currentTargetFps, pausedByRecovery ? State.PAUSED_BY_RECOVERY : null, pressure, nowNs);
    }

    public synchronized AdaptivePressurePolicy.Assessment assess(SessionMetrics.ControlWindow window, EncodingStatistics encodings,
                                                                  TransportProgress progress, FramePipelineProgress.Snapshot pipeline,
                                                                  int requestFps, int presentationFps, long nowNs) {
        return pressureEvaluator.assess(window, encodings, progress, pipeline, requestFps, presentationFps, nowNs);
    }

    public synchronized Evaluation evaluateAssessed(SessionMetrics.Sample sample, EncodingStatistics encodingStats,
                                                     TransportProgress transportProgress, TrafficEstimate traffic,
                                                     ApplePushStatus applePush, boolean appleIntervalRejected,
                                                     boolean appleRequestPacedRejected, DisplayScopeStatus displayScope,
                                                     Long candidateSingleDisplayId, EncodingCapabilities encodingCapabilities,
                                                     EncodingMode currentEncodingMode, int currentTargetFps, State hold,
                                                     TrafficPressure pressure, long nowNs) {
        lastApplePush = applePush == null ? ApplePushStatus.standardRfb() : applePush;
        lastDisplayScope = displayScope == null ? DisplayScopeStatus.initial() : displayScope;
        lastPressure = pressure;
        softBudget.invalidate();

        State blocked = holdReason(hold, nowNs);
        if (blocked != null) return hold(currentTargetFps, blocked, hold == null
                ? AdaptiveQualityController.Stage.STABLE : AdaptiveQualityController.Stage.UNKNOWN);

        boolean softBudgetConfirmed = observeBudget(traffic, nowNs);

        // 1. Baseline FPS stepping delegated to AdaptiveQualityController (preserves NFR-03 100%).
        AdaptiveQualityController.Decision fpsDecision = baselineFps(sample, transportProgress, currentTargetFps, nowNs);

        if (fpsDecision.fps() != currentTargetFps && fpsDecision.reason() != AdaptiveQualityController.Reason.NONE)
            return appliedLegacyRate(fpsDecision, currentTargetFps, nowNs);

        // 2. Evaluate additional traffic control levers (soft budget, push, single-display, encoding).
        AdaptiveTrafficPolicy.Plan plan = policy.chooseAdditionalAction(new AdaptiveTrafficPolicy.Input(
                qualitySettings,
                preferences,
                lastPressure,
                traffic,
                softBudgetConfirmed,
                lastApplePush,
                appleIntervalRejected,
                appleRequestPacedRejected,
                lastDisplayScope,
                candidateSingleDisplayId,
                encodingCapabilities,
                encodingStats,
                currentEncodingMode,
                currentTargetFps,
                budget.canAdjustNormal(nowNs),
                budget.canAdjustEncoding(nowNs),
                budget.currentToken() + 1L,
                nowNs));

        return planAction(fpsDecision, plan, nowNs);
    }

    private State holdReason(State requested, long now) {
        if (requested != null) {
            if (requested != State.VERIFYING_RATE) softBudget.pause();
            return requested;
        }
        if (budget.isInControlTransient(now)) {
            softBudget.pause();
            return verifyingAction ? State.VERIFYING : State.COOLDOWN;
        }
        return verifyingAction || lastApplePush.isTransitionInFlight() || lastDisplayScope.verifying()
                ? State.VERIFYING : null;
    }

    private Evaluation appliedLegacyRate(AdaptiveQualityController.Decision decision, int previous, long now) {
        boolean localOnly = lastApplePush.mode() == PushMode.DEFAULT_PUSH && decision.fps() < previous;
        lastAction = new TrafficAction(budget.nextToken(), Kind.ADJUST_FPS, localOnly ? Result.UNSUPPORTED : Result.EFFECTIVE,
                localOnly ? "apple_default_push_local_fps_only" : decision.reason().name(),
                previous, decision.fps(), null, null, now);
        serverLimitsFurtherOptimization = localOnly;
        state = State.ADJUSTING;
        return new Evaluation(decision, TrafficAction.none(), snapshot(false));
    }

    private Evaluation hold(int current, State held, AdaptiveQualityController.Stage stage) {
        state = held;
        var decision = new AdaptiveQualityController.Decision(current, stage, AdaptiveQualityController.Reason.NONE);
        return new Evaluation(decision, TrafficAction.none(), snapshot(false));
    }

    private Evaluation planAction(AdaptiveQualityController.Decision fpsDecision, AdaptiveTrafficPolicy.Plan plan, long nowNs) {
        TrafficAction action = softBudget.eligible(plan.action(), nowNs);
        if (action.kind() == Kind.ADJUST_FPS) {
            action = action.withToken(budget.nextToken(), nowNs);
            softBudget.plan(action);
            return new Evaluation(fpsDecision, action, snapshot(false));
        }
        serverLimitsFurtherOptimization = plan.serverLimitsFurtherOptimization();
        softBudgetUnreachable = plan.softBudgetUnreachable();
        if (action.isActionable()) {
            long token = budget.nextToken();
            action = action.withToken(token, nowNs);
            lastAction = action;
            if (action.kind() == Kind.SWITCH_ENCODING) {
                budget.recordEncodingAction(nowNs);
                budget.beginSyncAwareControlTransient(nowNs);
                verifyingAction = true;
                state = State.VERIFYING;
            } else if (action.kind() == Kind.SWITCH_DISPLAY_SCOPE || action.kind() == Kind.ADJUST_APPLE_PUSH) {
                budget.recordNormalAction(nowNs);
                budget.beginSyncAwareControlTransient(nowNs);
                verifyingAction = true;
                state = State.VERIFYING;
            } else if (action.kind() == Kind.SOFT_BUDGET_UNREACHABLE) {
                state = State.PRESSURE_DETECTED;
            }
            return new Evaluation(fpsDecision, action, snapshot(false));
        }

        // Update steady state
        if (fpsDecision.stage() == AdaptiveQualityController.Stage.WARMING_UP) {
            state = State.WARMING_UP;
        } else if (lastPressure.isStressed()) {
            state = budget.canAdjustNormal(nowNs) ? State.PRESSURE_DETECTED : State.COOLDOWN;
        } else {
            state = State.STABLE;
        }
        return new Evaluation(fpsDecision, TrafficAction.none(), snapshot(false));
    }

    private AdaptiveQualityController.Decision baselineFps(SessionMetrics.Sample sample, TransportProgress progress,
                                                           int current, long now) {
        if (!externallyMeasuredFps) return fpsController.evaluate(sample, progress, now);
        return new AdaptiveQualityController.Decision(current, AdaptiveQualityController.Stage.STABLE,
                AdaptiveQualityController.Reason.NONE);
    }

    private boolean observeBudget(TrafficEstimate traffic, long nowNs) {
        int previous = softBudget.cap();
        boolean confirmed = softBudget.observe(traffic, preferences.softBudgetMbPerMin(), qualitySettings.cap(), nowNs);
        if (previous != softBudget.cap()) fpsController.updateExternalFpsCap(softBudget.cap());
        return confirmed;
    }

    public synchronized TrafficControlStatus status(boolean pausedByRecovery) {
        return snapshot(pausedByRecovery);
    }

    private TrafficControlStatus snapshot(boolean pausedByRecovery) {
        return new TrafficControlStatus(
                pausedByRecovery ? State.PAUSED_BY_RECOVERY : state,
                lastPressure,
                lastApplePush,
                lastDisplayScope,
                lastAction,
                preferences.softBudgetMbPerMin(),
                softBudgetUnreachable,
                preferences.autoEncoding(),
                preferences.weakNetSingleDisplay(),
                preferences.experimentalApplePushControl(),
                preferences.experimentalRuntimeEncodingSwitch(),
                serverLimitsFurtherOptimization);
    }
}
