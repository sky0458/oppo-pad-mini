package io.github.externalvnc.common;

/** Controlled diagnostic reasons explaining the active TrafficPressure classification (FR-04). */
public enum TrafficPressureReason {
    NONE,
    INSUFFICIENT_SAMPLES,
    STATIC_OR_IDLE,
    LARGE_RECTANGLE_RECEIVING,
    SLOW_NETWORK_PROGRESS,
    MICRO_PROGRESS_TRICKLE,
    DECODE_LATENCY_HIGH,
    RENDER_QUEUE_BACKLOG,
    APPLY_OR_DRAW_LAG,
    INPUT_QUEUE_BACKLOG,
    MULTI_DIMENSION_STRESS
}
