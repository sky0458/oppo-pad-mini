package io.github.externalvnc.common;

/** Independent end-to-end health state of the remote frame pipeline (FR-02). */
public enum FrameHealthState {
    /** Waiting for a complete valid seed frame after connect, resize, or display switch. */
    WAITING_SEED,
    /** Frames are being received, decoded, applied, and drawn normally. */
    CURRENT,
    /** Desktop is static with no concrete evidence of stall. */
    IDLE,
    /** Meaningful input or pending refresh lacks pixel progress; bounded probe permitted. */
    SUSPECTED,
    /** Remote pixel delivery appears stalled despite protocol/network liveness or probe timeout. */
    RECEIVE_STALLED,
    /** Large frame or heavy decode is still making progress slowly. */
    DECODE_SLOW,
    /** Validated frames exist on Reader/Service boundary but are not being enqueued to output. */
    PUBLISH_STALLED,
    /** Enqueued frames are not being applied to the UI Bitmap within the observation window. */
    APPLY_STALLED,
    /** Applied Bitmap is not completing View draw callbacks while output is visible. */
    DRAW_STALLED,
    /** Bounded automatic or manual frame recovery is actively running. */
    RECOVERING,
    /** Automatic recovery budget is exhausted; valid complete frames are still accepted. */
    RECOVERY_EXHAUSTED,
    /** Local output is backgrounded, detached, showing diagnostics pattern, or switching displays. */
    SUSPENDED
}
