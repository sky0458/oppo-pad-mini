package io.github.externalvnc.common;

/** Tiered frame recovery actions ordered from lowest to highest disruption cost (FR-08). */
public enum FrameRecoveryLevel {
    NONE,
    L1_LOCAL_REDRAW,
    L2_LOCAL_SNAPSHOT,
    L3_REMOTE_REFRESH,
    L4_RECONNECT_TRANSPORT,
    L5_ENCODING_FALLBACK
}
