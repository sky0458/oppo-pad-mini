package io.github.externalvnc.service;

import io.github.externalvnc.common.ConnectionHealth;
import io.github.externalvnc.common.FramePerformance;
import io.github.externalvnc.common.FramePerformance.Bottleneck;
import io.github.externalvnc.common.FramePipelineProgress;
import io.github.externalvnc.common.SessionMetrics;
import java.util.EnumSet;
import java.util.concurrent.TimeUnit;

/** Samples only on the UI status tick, away from frame callbacks and the decoder. */
final class FramePerformanceCollector {
    private FramePerformance latest;
    private long nextSampleNs;

    FramePerformance latest() { return latest; }

    void update(long now, SessionMetrics metrics, FramePipelineProgress.Snapshot pipeline, ConnectionHealth health) {
        if (now < nextSampleNs) return;
        nextSampleNs = now + TimeUnit.SECONDS.toNanos(1);
        var samples = metrics.snapshot(true);
        var stages = metrics.timings().snapshot(true);
        long due = pipeline.presentationDueNs();
        long wait = due == 0 ? 0 : TimeUnit.NANOSECONDS.toMillis(Math.max(0, due - now));
        long overdue = due == 0 ? 0 : Math.max(0, pipeline.ageMs(due));
        Runtime runtime = Runtime.getRuntime();
        latest = new FramePerformance(stages, classify(samples, stages, pipeline, health, overdue),
                pipeline.ageMs(pipeline.pendingPixelsSinceNs()), wait, overdue, pipeline.pendingDirtyPixels(),
                pipeline.latestValidFrameSequence(), pipeline.appliedSequence(), pipeline.drawnSequence(),
                runtime.totalMemory() - runtime.freeMemory(), runtime.maxMemory());
    }

    private static Bottleneck classify(SessionMetrics.Sample samples, SessionMetrics.Performance stages,
                                       FramePipelineProgress.Snapshot pipeline, ConnectionHealth health, long overdue) {
        EnumSet<Bottleneck> causes = EnumSet.noneOf(Bottleneck.class);
        transportCauses(stages, pipeline, causes);
        if (pipeline.outputVisible()) outputCauses(samples, stages, overdue, causes);
        if (inputPressure(samples, pipeline))
            causes.add(Bottleneck.INPUT_PRESSURE);
        if (causes.size() > 1) return Bottleneck.MIXED;
        if (!causes.isEmpty()) return causes.iterator().next();
        if (health == ConnectionHealth.IDLE && pipeline.framebufferComplete()) return Bottleneck.IDLE;
        return samples.applied() > 0 && samples.drawn() > 0 ? Bottleneck.NORMAL : Bottleneck.UNKNOWN;
    }
    private static boolean inputPressure(SessionMetrics.Sample samples, FramePipelineProgress.Snapshot pipeline) {
        return samples.inputWaitP95Ms() >= 40 || pipeline.inputWaitMs() >= 100;
    }

    private static void transportCauses(SessionMetrics.Performance stages, FramePipelineProgress.Snapshot pipeline,
                                        EnumSet<Bottleneck> causes) {
        if (stages.payloadP95Ms() >= 100 || (pipeline.currentMsgStartNs() > 0
                && pipeline.ageMs(pipeline.readBlockedSinceNs()) >= 100)) causes.add(Bottleneck.NETWORK_WAIT);
        if (stages.decodeP95Ms() >= 40) causes.add(Bottleneck.DECODER_PRESSURE);
        if (stages.copyP95Ms() >= 8 && stages.copyNs() > stages.elapsedNs() / 4)
            causes.add(Bottleneck.COPY_PRESSURE);
    }

    private static void outputCauses(SessionMetrics.Sample samples, SessionMetrics.Performance stages, long overdue,
                                     EnumSet<Bottleneck> causes) {
        if (samples.applyP95Ms() >= 25 || stages.uiQueueP95Ms() >= 50 || overdue >= 100)
            causes.add(Bottleneck.UI_APPLY_PRESSURE);
        if (stages.drawP95Ms() >= 25) causes.add(Bottleneck.DRAW_PRESSURE);
    }

}
