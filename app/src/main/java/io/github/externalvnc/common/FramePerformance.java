package io.github.externalvnc.common;

/** Latest bounded observation of the local frame pipeline. Times and ages use the monotonic clock. */
public record FramePerformance(SessionMetrics.Performance stages, Bottleneck bottleneck, long queuedAgeMs,
                               long plannedWaitMs, long overdueMs, int dirtyPixels, long trustedSequence,
                               long appliedSequence, long drawnSequence, long liveHeapBytes, long heapBudgetBytes) {
    public enum Bottleneck {
        NORMAL, IDLE, NETWORK_WAIT, DECODER_PRESSURE, FRAMEBUFFER_LOCK, COPY_PRESSURE, UI_APPLY_PRESSURE,
        DRAW_PRESSURE, NATIVE_PRESENTATION_PRESSURE, MEMORY_PRESSURE, INPUT_PRESSURE, MIXED, UNKNOWN
    }
}
