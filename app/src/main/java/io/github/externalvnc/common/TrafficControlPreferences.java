package io.github.externalvnc.common;

/**
 * Pure-Java user preferences for v0.15.0 adaptive traffic control (FR-09, FR-14).
 *
 * <p>All five advanced options default strictly to OFF / unlimited so existing installations keep
 * 100% identical v0.14.1 runtime behavior until explicitly enabled by the user (NFR-03).
 */
public record TrafficControlPreferences(
        boolean autoEncoding,
        boolean weakNetSingleDisplay,
        double softBudgetMbPerMin,
        boolean experimentalApplePushControl,
        boolean experimentalRuntimeEncodingSwitch,
        boolean recommendSmallerDisplay) {

    public static final double UNLIMITED_BUDGET = 0.0;
    public static final double MIN_SOFT_BUDGET_MB_PER_MIN = 1.0;
    public static final double MAX_SOFT_BUDGET_MB_PER_MIN = 500.0;

    public TrafficControlPreferences(boolean autoEncoding, boolean weakNetSingleDisplay, double softBudgetMbPerMin,
                                     boolean experimentalApplePushControl, boolean experimentalRuntimeEncodingSwitch) {
        this(autoEncoding, weakNetSingleDisplay, softBudgetMbPerMin, experimentalApplePushControl,
                experimentalRuntimeEncodingSwitch, true);
    }

    public TrafficControlPreferences {
        if (!Double.isFinite(softBudgetMbPerMin) || softBudgetMbPerMin <= 0.0) {
            softBudgetMbPerMin = UNLIMITED_BUDGET;
        } else {
            softBudgetMbPerMin = Math.max(MIN_SOFT_BUDGET_MB_PER_MIN,
                    Math.min(MAX_SOFT_BUDGET_MB_PER_MIN, softBudgetMbPerMin));
        }
    }

    public static TrafficControlPreferences defaults() {
        return new TrafficControlPreferences(false, false, UNLIMITED_BUDGET, false, false);
    }

    public boolean hasSoftBudget() {
        return softBudgetMbPerMin > 0.0;
    }

    public boolean hasAnyExtensionsEnabled() {
        return autoEncoding || weakNetSingleDisplay || hasSoftBudget()
                || experimentalApplePushControl || experimentalRuntimeEncodingSwitch;
    }

    public TrafficControlPreferences withAutoEncoding(boolean value) {
        return new TrafficControlPreferences(value, weakNetSingleDisplay, softBudgetMbPerMin,
                experimentalApplePushControl, experimentalRuntimeEncodingSwitch, recommendSmallerDisplay);
    }

    public TrafficControlPreferences withWeakNetSingleDisplay(boolean value) {
        return new TrafficControlPreferences(autoEncoding, value, softBudgetMbPerMin,
                experimentalApplePushControl, experimentalRuntimeEncodingSwitch, recommendSmallerDisplay);
    }

    public TrafficControlPreferences withSoftBudgetMbPerMin(double value) {
        return new TrafficControlPreferences(autoEncoding, weakNetSingleDisplay, value,
                experimentalApplePushControl, experimentalRuntimeEncodingSwitch, recommendSmallerDisplay);
    }

    public TrafficControlPreferences withExperimentalApplePushControl(boolean value) {
        return new TrafficControlPreferences(autoEncoding, weakNetSingleDisplay, softBudgetMbPerMin,
                value, experimentalRuntimeEncodingSwitch, recommendSmallerDisplay);
    }

    public TrafficControlPreferences withExperimentalRuntimeEncodingSwitch(boolean value) {
        return new TrafficControlPreferences(autoEncoding, weakNetSingleDisplay, softBudgetMbPerMin,
                experimentalApplePushControl, value, recommendSmallerDisplay);
    }

    public TrafficControlPreferences withRecommendSmallerDisplay(boolean value) {
        return new TrafficControlPreferences(autoEncoding, weakNetSingleDisplay, softBudgetMbPerMin,
                experimentalApplePushControl, experimentalRuntimeEncodingSwitch, value);
    }
}
