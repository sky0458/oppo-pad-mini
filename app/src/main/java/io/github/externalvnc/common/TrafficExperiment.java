package io.github.externalvnc.common;

import java.util.Collections;
import java.util.Set;
import java.util.function.Predicate;

/** Release admission for traffic controls that require device verification. */
public enum TrafficExperiment {
    APPLE_INTERVAL,
    APPLE_REQUEST_PACING,
    APPLE_REGION,
    AUTOMATIC_DISPLAY,
    RUNTIME_ENCODING,
    AUTOMATIC_ENCODING,
    REMOTE_RESOLUTION;

    private static final Set<TrafficExperiment> DEVICE_VERIFIED = Collections.emptySet();

    public boolean available() {
        return DEVICE_VERIFIED.contains(this);
    }

    /** Intersects saved consent with the current transport's verified capabilities. */
    public static TrafficControlPreferences admit(TrafficControlPreferences preferences,
                                                  Predicate<TrafficExperiment> verified) {
        var chosen = preferences == null ? TrafficControlPreferences.defaults() : preferences;
        boolean runtimeEncoding = chosen.experimentalRuntimeEncodingSwitch() && verified.test(RUNTIME_ENCODING);
        boolean push = chosen.experimentalApplePushControl()
                && (verified.test(APPLE_INTERVAL) || verified.test(APPLE_REQUEST_PACING));
        return new TrafficControlPreferences(
                chosen.autoEncoding() && runtimeEncoding && verified.test(AUTOMATIC_ENCODING),
                chosen.weakNetSingleDisplay() && verified.test(AUTOMATIC_DISPLAY),
                chosen.softBudgetMbPerMin(), push, runtimeEncoding, chosen.recommendSmallerDisplay());
    }
}
