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

import io.github.externalvnc.common.FrameRate;
import java.util.Arrays;
import java.util.concurrent.TimeUnit;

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
    /** Consecutive valid traffic windows over budget required before triggering soft-budget control. */
    public static final int SOFT_BUDGET_CONFIRM_WINDOWS = 2;
    /** Hysteresis ratio (<= 85% of budget) required before lifting a soft-budget FPS cap. */
    public static final double SOFT_BUDGET_RELEASE_HYSTERESIS = 0.85;
    /** Minimum consecutive under-budget windows required before lifting a soft-budget FPS cap. */
    public static final int SOFT_BUDGET_RELEASE_MIN_WINDOWS = 5;
    /** Minimum sustained under-budget duration (40s) before lifting a soft-budget FPS cap. */
    public static final long SOFT_BUDGET_RELEASE_MIN_NS = TimeUnit.SECONDS.toNanos(40);

    private static final int[] RATES = FrameRate.values();

    public record Evaluation(
            AdaptiveQualityController.Decision fpsDecision,
            TrafficAction additionalAction,
            TrafficControlStatus status) { }

    private QualitySettings qualitySettings;
    private AdaptiveQualityController fpsController;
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
    private int consecutiveOverBudgetWindows;
    private int consecutiveUnderBudgetWindows;
    private long underBudgetSinceNs;
    private int softBudgetFpsCap;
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
        boolean budgetDisabled = !preferences.hasSoftBudget();
        boolean budgetRaised = prev.hasSoftBudget()
                && preferences.hasSoftBudget()
                && preferences.softBudgetMbPerMin() > prev.softBudgetMbPerMin();
        if (budgetDisabled || budgetRaised) {
            softBudgetUnreachable = false;
            clearSoftBudgetCap();
        }
    }

    public synchronized void reconfigureQuality(QualitySettings quality, int targetFps) {
        qualitySettings = quality;
        fpsController = new AdaptiveQualityController(quality, targetFps);
        if (!verifyingAction) state = State.WARMING_UP;
    }

    private void clearSoftBudgetCap() {
        softBudgetFpsCap = 0;
        consecutiveOverBudgetWindows = 0;
        consecutiveUnderBudgetWindows = 0;
        underBudgetSinceNs = 0L;
        fpsController.clearExternalFpsCap();
    }

    public synchronized int softBudgetFpsCap() {
        return softBudgetFpsCap;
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
        consecutiveOverBudgetWindows = 0;
    }

    public synchronized void beginControlTransient(long nowNs, long durationNs) {
        budget.beginControlTransient(nowNs, durationNs);
        consecutiveOverBudgetWindows = 0;
    }

    public synchronized void beginSyncAwareControlTransient(long nowNs) {
        budget.beginSyncAwareControlTransient(nowNs);
        consecutiveOverBudgetWindows = 0;
    }

    public synchronized void onTransientFrameSynced(long nowNs) {
        budget.onTransientFrameSynced(nowNs);
    }

    public synchronized void recordActionOutcome(long token, Result result, String detail, long nowNs) {
        if (token <= 0L || lastAction.token() != token) return;
        lastAction = lastAction.withResult(result, detail, nowNs);
        verifyingAction = lastAction.result() == Result.VERIFYING;
        state = switch (lastAction.result()) {
            case VERIFYING -> State.VERIFYING;
            case CANCELLED -> State.STABLE;
            case NONE, PENDING -> state;
            default -> State.COOLDOWN;
        };
    }

    public synchronized void cancelPendingForPreemption(String reason, long nowNs) {
        if (lastAction.result() == Result.PENDING || lastAction.result() == Result.VERIFYING) {
            lastAction = lastAction.withResult(Result.CANCELLED, reason, nowNs);
        }
        verifyingAction = false;
        consecutiveOverBudgetWindows = 0;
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
            consecutiveOverBudgetWindows = 0;
            state = State.PAUSED_BY_RECOVERY;
            AdaptiveQualityController.Decision hold = new AdaptiveQualityController.Decision(
                    currentTargetFps, AdaptiveQualityController.Stage.UNKNOWN,
                    AdaptiveQualityController.Reason.NONE);
            return new Evaluation(hold, TrafficAction.none(), snapshot(true));
        }

        // Control-transient exclusion window: do NOT trigger downgrades on self-induced full frames (UT-34, RT-26).
        if (budget.isInControlTransient(nowNs)) {
            consecutiveOverBudgetWindows = 0;
            AdaptiveQualityController.Decision hold = new AdaptiveQualityController.Decision(
                    currentTargetFps, AdaptiveQualityController.Stage.STABLE,
                    AdaptiveQualityController.Reason.NONE);
            state = verifyingAction ? State.VERIFYING : State.COOLDOWN;
            return new Evaluation(hold, TrafficAction.none(), snapshot(false));
        }

        // Single-variable arbitration (FR-09 / BUG-09 / RT-23): check active protocol verification
        // BEFORE baseline FPS stepping so FPS never steps mid-verification!
        if (verifyingAction || lastApplePush.isTransitionInFlight() || lastDisplayScope.verifying()) {
            state = State.VERIFYING;
            AdaptiveQualityController.Decision hold = new AdaptiveQualityController.Decision(
                    currentTargetFps, AdaptiveQualityController.Stage.STABLE,
                    AdaptiveQualityController.Reason.NONE);
            return new Evaluation(hold, TrafficAction.none(), snapshot(false));
        }

        updateSoftBudgetWindowTracking(traffic, nowNs);
        boolean softBudgetConfirmed = consecutiveOverBudgetWindows >= SOFT_BUDGET_CONFIRM_WINDOWS;

        // 1. Baseline FPS stepping delegated to AdaptiveQualityController (preserves NFR-03 100%).
        AdaptiveQualityController.Decision fpsDecision = baselineFps(sample, transportProgress, currentTargetFps, nowNs);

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
            state = State.ADJUSTING;
            return new Evaluation(fpsDecision, TrafficAction.none(), snapshot(false));
        }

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

        serverLimitsFurtherOptimization = plan.serverLimitsFurtherOptimization();
        softBudgetUnreachable = plan.softBudgetUnreachable();

        TrafficAction action = plan.action();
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
            } else if (action.kind() == Kind.ADJUST_FPS) {
                budget.recordNormalAction(nowNs);
                if (action.toFps() > 0 && qualitySettings.fixedFps() == 0) {
                    softBudgetFpsCap = action.toFps();
                    fpsController.applyExternalFpsCap(action.toFps(), softBudgetFpsCap, nowNs);
                    consecutiveOverBudgetWindows = 0;
                    consecutiveUnderBudgetWindows = 0;
                    underBudgetSinceNs = 0L;
                }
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

    private AdaptiveQualityController.Decision baselineFps(SessionMetrics.Sample sample, TransportProgress progress,
                                                           int current, long now) {
        if (!externallyMeasuredFps) return fpsController.evaluate(sample, progress, now);
        return new AdaptiveQualityController.Decision(current, AdaptiveQualityController.Stage.STABLE,
                AdaptiveQualityController.Reason.NONE);
    }

    private void updateSoftBudgetWindowTracking(TrafficEstimate traffic, long nowNs) {
        if (!preferences.hasSoftBudget() || traffic == null || !traffic.isValidSample()) {
            consecutiveOverBudgetWindows = 0;
            consecutiveUnderBudgetWindows = 0;
            underBudgetSinceNs = 0L;
            return;
        }
        double limit = preferences.softBudgetMbPerMin();
        double observed = traffic.estimatedMbPerMin();
        if (observed > limit) {
            consecutiveOverBudgetWindows++;
            consecutiveUnderBudgetWindows = 0;
            underBudgetSinceNs = 0L;
            return;
        }
        consecutiveOverBudgetWindows = 0;
        softBudgetUnreachable = false;
        if (softBudgetFpsCap > 0 && observed <= limit * SOFT_BUDGET_RELEASE_HYSTERESIS) {
            if (consecutiveUnderBudgetWindows == 0) {
                underBudgetSinceNs = nowNs;
            }
            consecutiveUnderBudgetWindows++;
            if (consecutiveUnderBudgetWindows >= SOFT_BUDGET_RELEASE_MIN_WINDOWS
                    && nowNs - underBudgetSinceNs >= SOFT_BUDGET_RELEASE_MIN_NS) {
                int nextCap = raiseOneFpsStep(softBudgetFpsCap, qualitySettings.cap());
                if (nextCap >= qualitySettings.cap()) {
                    softBudgetFpsCap = 0;
                    fpsController.clearExternalFpsCap();
                } else {
                    softBudgetFpsCap = nextCap;
                    fpsController.updateExternalFpsCap(softBudgetFpsCap);
                }
                consecutiveUnderBudgetWindows = 0;
                underBudgetSinceNs = 0L;
            }
        } else {
            consecutiveUnderBudgetWindows = 0;
            underBudgetSinceNs = 0L;
        }
    }

    private static int raiseOneFpsStep(int currentCap, int policyCap) {
        int idx = Arrays.binarySearch(RATES, FrameRate.normalize(currentCap));
        if (idx < 0 || idx + 1 >= RATES.length) return policyCap;
        return Math.min(policyCap, RATES[idx + 1]);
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
