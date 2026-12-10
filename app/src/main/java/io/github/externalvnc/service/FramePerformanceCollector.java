package io.github.externalvnc.service;

import io.github.externalvnc.common.FramePerformance;
import io.github.externalvnc.common.FramePerformance.Bottleneck;
import io.github.externalvnc.common.FramePipelineProgress;
import io.github.externalvnc.common.SessionMetrics;
import java.util.concurrent.TimeUnit;

/** Samples only on the UI status tick, away from frame callbacks and the decoder. */
final class FramePerformanceCollector {
    private FramePerformance latest;
    private long nextSampleNs;

    FramePerformance latest() { return latest; }

    void update(long now, SessionMetrics metrics, FramePipelineProgress.Snapshot pipeline, Bottleneck bottleneck) {
        if (now < nextSampleNs) return;
        nextSampleNs = now + TimeUnit.SECONDS.toNanos(1);
        var stages = metrics.timings().snapshot(true);
        long due = pipeline.presentationDueNs();
        long wait = due == 0 ? 0 : TimeUnit.NANOSECONDS.toMillis(Math.max(0, due - now));
        long overdue = due == 0 ? 0 : Math.max(0, pipeline.ageMs(due));
        Runtime runtime = Runtime.getRuntime();
        latest = new FramePerformance(stages, bottleneck,
                pipeline.ageMs(pipeline.pendingPixelsSinceNs()), wait, overdue, pipeline.pendingDirtyPixels(),
                pipeline.latestValidFrameSequence(), pipeline.appliedSequence(), pipeline.drawnSequence(),
                runtime.totalMemory() - runtime.freeMemory(), runtime.maxMemory());
    }

}
