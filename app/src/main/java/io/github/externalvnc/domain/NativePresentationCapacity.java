package io.github.externalvnc.domain;

import io.github.externalvnc.common.FramePipelineProgress;
import io.github.externalvnc.common.SessionMetrics;

/** Measured worker delivery capacity. Does not claim physical scan-out. */
public final class NativePresentationCapacity {
    private NativePresentationCapacity() { }

    public static boolean proven(SessionMetrics.Sample rates, SessionMetrics.Performance times,
                                 FramePipelineProgress.Snapshot pipeline) {
        return proven(rates, times, pipeline, 1000.0 / Math.max(1, times.presentation().targetFps()));
    }

    static boolean proven(SessionMetrics.Sample rates, SessionMetrics.Performance times,
                          FramePipelineProgress.Snapshot pipeline, double period) {
        if (!pipeline.outputVisible() || pipeline.outputSwitching()
                || pipeline.nativePixelCommitSourceSequence() <= 0) return false;
        var p = times.presentation();
        return p.targetFps() > 0 && rates.drawFps() >= .9 * 1000 / period
                && p.intervalP95Ms() > 0 && p.intervalP95Ms() <= 2 * period
                && rates.applyP95Ms() >= 0 && rates.applyP95Ms() <= period
                && times.drawP95Ms() >= 0 && times.drawP95Ms() <= period
                && times.decodeToDrawP95Ms() >= 0 && times.decodeToDrawP95Ms() <= Math.max(50, 2 * period)
                && AdaptivePressurePolicy.presentationOverdueMs(pipeline) <= period
                && rates.renderAgeMs() <= 100 && rates.peakRenderAgeMs() <= 100
                && rates.inputWaitP95Ms() < 40 && times.uiQueueP95Ms() < period;
    }
}
