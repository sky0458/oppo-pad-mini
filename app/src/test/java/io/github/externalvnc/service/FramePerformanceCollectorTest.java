package io.github.externalvnc.service;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertSame;

import io.github.externalvnc.common.FramePerformance;
import io.github.externalvnc.common.FramePerformance.Bottleneck;
import io.github.externalvnc.common.FramePipelineProgress;
import io.github.externalvnc.common.SessionMetrics;
import io.github.externalvnc.common.TrafficPressure;
import io.github.externalvnc.domain.AdaptivePressurePolicy;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.Test;

public class FramePerformanceCollectorTest {
    private static final long SEC = TimeUnit.SECONDS.toNanos(1);
    private static final long MS = TimeUnit.MILLISECONDS.toNanos(1);
    private final AtomicLong now = new AtomicLong(SEC);
    private final SessionMetrics metrics = new SessionMetrics(now::get);
    private final FramePipelineProgress pipeline = new FramePipelineProgress(1, now::get);
    private final FramePerformanceCollector sampler = new FramePerformanceCollector();

    @Test public void reportsPlannedAndOverdueWorkSeparatelyAndSamplesAtMostOncePerSecond() {
        pipeline.recordGenerationChanged(1, SEC);
        pipeline.recordTrustedFrameDecoded(1, 7, true, SEC);
        pipeline.recordOutputState(FramePipelineProgress.OutputType.PAD, 1, true, false, SEC);
        pipeline.recordPendingPixels(1, 512, SEC);
        pipeline.recordPresentationDue(3 * SEC);
        var expected = at(2 * SEC);
        assertEquals(Bottleneck.UNKNOWN, expected.bottleneck());
        assertEquals(1000, expected.plannedWaitMs());
        assertEquals(0, expected.overdueMs());
        assertEquals(7, expected.trustedSequence());
        assertEquals(512, expected.dirtyPixels());
        assertSame(expected, at(2 * SEC + 999 * MS));

        var late = at(4 * SEC);
        assertEquals(Bottleneck.UI_APPLY_PRESSURE, late.bottleneck());
        assertEquals(1000, late.overdueMs());
        assertEquals(0, late.plannedWaitMs());
    }

    @Test public void socketReadAndDrawingNeedSeparateEvidenceBeforeReportingMixedPressure() {
        pipeline.recordGenerationChanged(1, SEC);
        pipeline.recordOutputState(FramePipelineProgress.OutputType.PAD, 1, true, false, SEC);
        for (int i = 0; i < 6; i++) {
            metrics.received(2 * MS, 2 * MS, 1);
            metrics.decodedRectangle(0, 100, 200, 200, 250 * MS, 2 * MS);
            metrics.timings().recordStage(SessionMetrics.Stage.DRAW, 35 * MS);
        }
        assertEquals(Bottleneck.MIXED, at(3 * SEC).bottleneck());
        pipeline.recordOutputVisible(false, 3 * SEC);
        assertEquals(Bottleneck.NETWORK_WAIT, at(4 * SEC).bottleneck());
        pipeline.recordTrustedFrameDecoded(1, 1, true, 4 * SEC);
        assertEquals(Bottleneck.IDLE, at(6 * SEC).bottleneck());
    }

    private FramePerformance at(long timestamp) {
        now.set(timestamp);
        var snapshot = pipeline.snapshot(timestamp);
        var assessment = AdaptivePressurePolicy.assess(metrics.snapshot(true), metrics.timings().snapshot(true),
                snapshot, TrafficPressure.initial());
        sampler.update(timestamp, metrics, snapshot, assessment.summary());
        return sampler.latest();
    }
}
