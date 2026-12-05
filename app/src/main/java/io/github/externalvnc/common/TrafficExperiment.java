package io.github.externalvnc.common;

import java.util.Collections;
import java.util.Set;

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
}
