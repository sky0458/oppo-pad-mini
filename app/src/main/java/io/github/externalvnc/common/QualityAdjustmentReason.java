package io.github.externalvnc.common;

/**
 * Cross-layer FPS / quality adjustment reason surfaced by {@code SessionService.TransportStatus}
 * so the Controller layer renders UI hints without depending on {@code domain} types.
 */
public enum QualityAdjustmentReason {
    NONE,
    USER_CHANGED,
    LOCAL_RENDER_PRESSURE,
    RECEIVE_DECODE_PRESSURE,
    INPUT_BACKLOG,
    RECOVERY_PROBE,
    PROBE_REVERTED
}
