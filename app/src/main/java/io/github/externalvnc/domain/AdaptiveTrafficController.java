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
 * Single unified runtime traffic and FPS decision engine (FR-08, FR-09).
 *
 * <p>Delegates baseline FPS stepping to {@link AdaptiveQualityController} so when all v0.15.0
 * advanced toggles are OFF ({@link TrafficControlPreferences#defaults()}), runtime behavior is 100%
 * identical to v0.14.1 (NFR-03). Adds multi-dimensional pressure diagnosis, soft traffic budget
 * guidance, experimental Apple Push control, server single-display narrowing, and runtime encoding
 * switching under a single cooldown and control-transient budget.
 */
public final class AdaptiveTrafficController {
    public record Evaluation(
            AdaptiveQualityController.Decision fpsDecision,
            TrafficAction additionalAction,
            TrafficControlStatus status) { }

    private final QualitySettings qualitySettings;
    private final AdaptiveQualityController fpsController;
    private final TrafficPressureEvaluator pressureEvaluator;
    private final TrafficAdjustmentBudget budget;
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
        preferences = next == null ? TrafficControlPreferences.defaults() : next;
        if (!preferences.hasSoftBudget()) {
            softBudgetUnreachable = false;
        }
    }

    public synchronized TrafficControlPreferences preferences() {
        return preferences;
    }

    public synchronized void beginControlTransient(long nowNs) {
        budget.beginControlTransient(nowNs);
    }

    public synchronized void beginControlTransient(long nowNs, long durationNs) {
        budget.beginControlTransient(nowNs, durationNs);
    }

    public synchronized void recordActionOutcome(long token, Result result, String detail, long nowNs) {
        if (lastAction.token() == token && token > 0L) {
            lastAction = lastAction.withResult(result, detail, nowNs);
        }
        if (result == Result.VERIFYING) {
            verifyingAction = true;
            state = State.VERIFYING;
        } else {
            verifyingAction = false;
            if (result == Result.ROLLED_BACK) {
                state = State.COOLDOWN;
            } else if (result == Result.EFFECTIVE) {
                state = State.COOLDOWN;
            } else if (result == Result.CANCELLED) {
                state = State.STABLE;
            }
        }
    }

    public synchronized void cancelPendingForPreemption(String reason, long nowNs) {
        if (verifyingAction || lastAction.result() == Result.PENDING || lastAction.result() == Result.VERIFYING) {
            lastAction = lastAction.withResult(Result.CANCELLED, reason, nowNs);
        }
        verifyingAction = false;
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
        lastApplePush = applePush == null ? ApplePushStatus.standardRfb() : applePush;
        lastDisplayScope = displayScope == null ? DisplayScopeStatus.initial() : displayScope;

        // Always update pressure diagnostics so UI & logs remain accurate even when paused.
        lastPressure = pressureEvaluator.evaluate(sample, encodingStats, transportProgress,
                pipeline, currentTargetFps, nowNs);

        if (pausedByRecovery) {
            state = State.PAUSED_BY_RECOVERY;
            AdaptiveQualityController.Decision hold = new AdaptiveQualityController.Decision(
                    currentTargetFps, AdaptiveQualityController.Stage.UNKNOWN,
                    AdaptiveQualityController.Reason.NONE);
            return new Evaluation(hold, TrafficAction.none(), snapshot(true));
        }

        // Control-transient exclusion window: do NOT trigger downgrades on self-induced full frames (UT-34).
        if (budget.isInControlTransient(nowNs)) {
            AdaptiveQualityController.Decision hold = new AdaptiveQualityController.Decision(
                    currentTargetFps, AdaptiveQualityController.Stage.STABLE,
                    AdaptiveQualityController.Reason.NONE);
            state = verifyingAction ? State.VERIFYING : State.COOLDOWN;
            return new Evaluation(hold, TrafficAction.none(), snapshot(false));
        }

        // 1. Baseline FPS stepping delegated to AdaptiveQualityController (preserves NFR-03 100%).
        AdaptiveQualityController.Decision fpsDecision = fpsController.evaluate(sample, transportProgress, nowNs);

        boolean fpsChanged = fpsDecision.fps() != currentTargetFps
                && fpsDecision.reason() != AdaptiveQualityController.Reason.NONE;
        if (fpsChanged) {
            boolean appleDefaultNoRealPushDrop = lastApplePush.mode() == PushMode.DEFAULT_PUSH
                    && fpsDecision.fps() < currentTargetFps;
            long token = budget.nextToken();
            lastAction = new TrafficAction(
                    token,
                    Kind.ADJUST_FPS,
                    appleDefaultNoRealPushDrop ? Result.UNSUPPORTED : Result.EFFECTIVE,
                    appleDefaultNoRealPushDrop ? "apple_default_push_local_fps_only" : fpsDecision.reason().name(),
                    currentTargetFps,
                    fpsDecision.fps(),
                    null,
                    null,
                    nowNs);
            serverLimitsFurtherOptimization = appleDefaultNoRealPushDrop;
            // Notice: do NOT consume normalCooldown for pure baseline FPS unless an extension runs,
            // OR keep single-variable rule: never also trigger push/display/encoding in the same window!
            state = State.ADJUSTING;
            return new Evaluation(fpsDecision, TrafficAction.none(), snapshot(false));
        }

        // While verifying an experimental push / display / encoding action, hold new adjustments.
        if (verifyingAction || lastApplePush.verifying() || lastDisplayScope.verifying()) {
            state = State.VERIFYING;
            return new Evaluation(fpsDecision, TrafficAction.none(), snapshot(false));
        }

        // 2. Evaluate additional v0.15.0 traffic control levers (soft budget, push, single-display, encoding).
        AdaptiveTrafficPolicy.Plan plan = policy.chooseAdditionalAction(new AdaptiveTrafficPolicy.Input(
                qualitySettings,
                preferences,
                lastPressure,
                traffic,
                lastApplePush,
                appleIntervalRejected,
                appleRequestPacedRejected,
                lastDisplayScope,
                candidateSingleDisplayId,
                encodingCapabilities,
                currentEncodingMode,
                currentTargetFps,
                budget.canAdjustNormal(nowNs),
                budget.canAdjustEncoding(nowNs),
                budget.currentToken() + 1L,
                nowNs));

        serverLimitsFurtherOptimization = plan.serverLimitsFurtherOptimization();
        softBudgetUnreachable = plan.softBudgetUnreachable();

        TrafficAction action = plan.action();
        if (action.isActionable()) {
            long token = budget.nextToken();
            action = new TrafficAction(token, action.kind(), action.result(), action.detail(),
                    action.fromFps(), action.toFps(), action.displayId(), action.targetEncoding(), nowNs);
            lastAction = action;
            if (action.kind() == Kind.SWITCH_ENCODING) {
                budget.recordEncodingAction(nowNs);
                budget.beginControlTransient(nowNs);
                verifyingAction = true;
                state = State.VERIFYING;
            } else if (action.kind() == Kind.SWITCH_DISPLAY_SCOPE || action.kind() == Kind.ADJUST_APPLE_PUSH) {
                budget.recordNormalAction(nowNs);
                budget.beginControlTransient(nowNs);
                verifyingAction = true;
                state = State.VERIFYING;
            } else if (action.kind() == Kind.ADJUST_FPS) {
                budget.recordNormalAction(nowNs);
                state = State.ADJUSTING;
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
