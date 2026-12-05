package io.github.externalvnc.common;

/** Declaration order determines priority when multiple repaint intents are pending. */
public enum RefreshReason {
    INITIAL_SYNC, DESKTOP_RESIZE, RENDER_RECOVERY, SUBSCRIPTION_REBIND, USER_REFRESH,
    DISPLAY_SELECTION, HEALTH_PROBE, APPLE_REARM, INCREMENTAL
}
