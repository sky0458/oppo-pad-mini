package io.github.externalvnc.common;

/** Controlled diagnostic reason codes explaining the current {@link FrameHealthState}. */
public enum FrameHealthReason {
    NONE,
    WAITING_INITIAL_SEED,
    STATIC_DESKTOP,
    OUTPUT_BACKGROUNDED,
    OUTPUT_SWITCHING,
    LARGE_MESSAGE_READING,
    UNANSWERED_MEANINGFUL_INPUT,
    PIXEL_PROGRESS_MISSING,
    NON_PIXEL_ONLY_TRAFFIC,
    REMOTE_REFRESH_TIMED_OUT,
    MANUAL_RECONNECT_REQUIRED,
    PUBLISH_LAG,
    APPLY_LAG,
    DRAW_LAG,
    RENDER_FAILURE,
    RECOVERY_ACTIVE,
    BUDGET_EXHAUSTED,
    TRANSPORT_STALLED
}
