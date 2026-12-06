package io.github.externalvnc.common;

/**
 * Pure-Java immutable snapshot of adaptive traffic control state for Viewer UI and diagnostics
 * (FR-08, FR-09, FR-15).
 */
public record TrafficControlStatus(
        State state,
        TrafficPressure pressure,
        TrafficControlMode.ApplePushStatus applePush,
        DisplayScopeStatus displayScope,
        TrafficAction lastAction,
        double softBudgetMbPerMin,
        boolean softBudgetExceededUnreachable,
        boolean autoEncodingEnabled,
        boolean weakNetSingleDisplayEnabled,
        boolean experimentalApplePushEnabled,
        boolean experimentalEncodingSwitchEnabled,
        boolean serverLimitsFurtherOptimization) {

    public enum State {
        WARMING_UP,
        STABLE,
        PRESSURE_DETECTED,
        ADJUSTING,
        VERIFYING,
        VERIFYING_RATE,
        ROLLING_BACK,
        PAUSED_BY_RECOVERY,
        PAUSED_BY_OUTPUT,
        PAUSED_BY_REMOTE_CONTROL,
        COOLDOWN,
        CONTROL_LIMIT_REACHED
    }

    public TrafficControlStatus {
        state = state == null ? State.WARMING_UP : state;
        pressure = pressure == null ? TrafficPressure.initial() : pressure;
        applePush = applePush == null ? TrafficControlMode.ApplePushStatus.standardRfb() : applePush;
        displayScope = displayScope == null ? DisplayScopeStatus.initial() : displayScope;
        lastAction = lastAction == null ? TrafficAction.none() : lastAction;
        softBudgetMbPerMin = Double.isFinite(softBudgetMbPerMin) && softBudgetMbPerMin > 0.0
                ? softBudgetMbPerMin : 0.0;
    }

    public static TrafficControlStatus initial() {
        return new TrafficControlStatus(
                State.WARMING_UP,
                TrafficPressure.initial(),
                TrafficControlMode.ApplePushStatus.standardRfb(),
                DisplayScopeStatus.initial(),
                TrafficAction.none(),
                0.0,
                false,
                false,
                false,
                false,
                false,
                false);
    }

    public TrafficControlStatus withPausedByRecovery(boolean paused) {
        return withState(paused ? State.PAUSED_BY_RECOVERY : null);
    }

    public TrafficControlStatus withState(State next) {
        if (next == null || next == state) return this;
        return new TrafficControlStatus(
                next, pressure, applePush, displayScope, lastAction,
                softBudgetMbPerMin, softBudgetExceededUnreachable, autoEncodingEnabled,
                weakNetSingleDisplayEnabled, experimentalApplePushEnabled,
                experimentalEncodingSwitchEnabled, serverLimitsFurtherOptimization);
    }

    public TrafficControlStatus withApplePush(TrafficControlMode.ApplePushStatus next) {
        if (applePush.equals(next)) return this;
        return new TrafficControlStatus(state, pressure, next, displayScope, lastAction, softBudgetMbPerMin,
                softBudgetExceededUnreachable, autoEncodingEnabled, weakNetSingleDisplayEnabled,
                experimentalApplePushEnabled, experimentalEncodingSwitchEnabled, serverLimitsFurtherOptimization);
    }
}
