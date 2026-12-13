package io.github.externalvnc.domain;

import static org.junit.Assert.*;

import io.github.externalvnc.common.FramePerformance.Bottleneck;
import io.github.externalvnc.common.FramePipelineProgress;
import io.github.externalvnc.common.SessionMetrics;
import io.github.externalvnc.common.TrafficPressure;
import io.github.externalvnc.common.TrafficPressure.Level;
import io.github.externalvnc.common.TrafficPressureReason;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.Test;

public class AdaptivePressurePolicyTest {
    private static final long SECOND = TimeUnit.SECONDS.toNanos(1);
    private static final long MS = TimeUnit.MILLISECONDS.toNanos(1);
    private final AtomicLong now = new AtomicLong(SECOND);
    private final SessionMetrics metrics = new SessionMetrics(now::get);
    private final FramePipelineProgress pipeline = new FramePipelineProgress(1, now::get);

    @Test public void idleAndUnknownDoNotBecomeNetworkPressure() {
        assertEquals(Bottleneck.UNKNOWN, assess(TrafficPressure.initial()).primary());
        pipeline.recordGenerationChanged(1, now.get());
        pipeline.recordTrustedFrameDecoded(1, 1, true, now.get());
        advance();
        var idle = assess(TrafficPressure.initial());
        assertEquals(Bottleneck.IDLE, idle.primary());
        assertEquals(Bottleneck.UNKNOWN, idle.secondary());
        assertEquals(Level.NORMAL, idle.level());
        assertFalse(idle.local());
        assertFalse(idle.request());
    }

    @Test public void healthySmallUpdatesRemainNormalAndPureDecodeHasNoPresentationPressure() {
        recordFrames(3, 2, 2);
        advance();
        assertEquals(Bottleneck.NORMAL, assess(TrafficPressure.initial()).summary());

        recordFrames(3, 160, 2);
        advance();
        var decoder = assess(TrafficPressure.initial());
        assertEquals(Bottleneck.DECODER_PRESSURE, decoder.primary());
        assertEquals(Level.SEVERE, decoder.level());
        assertFalse(decoder.local());
        assertTrue(decoder.request());
    }

    @Test public void localCopyAndDrawHaveTheirOwnEvidenceAndOutputSwitchExcludesThem() {
        showOutput(false);
        for (int update = 0; update < 8; update++) {
            metrics.timings().recordPixelCopy(1000, 80 * MS, false, false);
            metrics.timings().recordStage(SessionMetrics.Stage.DRAW, 25 * MS);
        }
        advance();
        var copy = assess(TrafficPressure.initial());
        assertEquals(Bottleneck.COPY_PRESSURE, copy.primary());
        assertEquals(Bottleneck.DRAW_PRESSURE, copy.secondary());
        assertEquals(Bottleneck.MIXED, copy.summary());
        assertTrue(copy.local());
        assertFalse(copy.request());
        showOutput(true);
        assertFalse(assess(TrafficPressure.initial()).local());
    }

    @Test public void prioritizesInputAndKeepsIndependentSocketEvidence() {
        showOutput(false);
        for (int update = 0; update < 3; update++) metrics.inputStarted(160 * MS);
        recordFrames(3, 1, 1);
        advance();
        var pressure = new TrafficPressure(TrafficPressure.Type.NETWORK_PRESSURE, Level.SEVERE,
                TrafficPressureReason.SLOW_NETWORK_PROGRESS, true, false, false, false,
                3, 0, true, false, now.get());
        var mixed = assess(pressure);
        assertEquals(Bottleneck.INPUT_PRESSURE, mixed.primary());
        assertEquals(Bottleneck.NETWORK_WAIT, mixed.secondary());
        assertTrue(mixed.request());
        assertEquals(Level.SEVERE, mixed.level());
        assertTrue(assess(TrafficPressure.initial()).request());
    }

    @Test public void aBriefCopyBurstIsDistinctFromPersistentUiAndInputQueuePressure() {
        showOutput(false);
        long began = now.get();
        pipeline.recordInputQueueState(1, began);
        for (int update = 0; update < 3; update++) {
            metrics.timings().recordPixelCopy(1000, 10 * MS, false, false);
            metrics.timings().recordStage(SessionMetrics.Stage.UI_QUEUE, 220 * MS);
        }
        advance();
        var mixed = assess(TrafficPressure.initial());
        assertEquals(Bottleneck.INPUT_PRESSURE, mixed.primary());
        assertEquals(Bottleneck.UI_APPLY_PRESSURE, mixed.secondary());
        assertTrue(mixed.local());
        assertFalse(mixed.request());
        assertEquals(Level.SEVERE, mixed.level());
    }

    @Test public void requestAndPresentationBudgetsUseTheirOwnCadenceAndShareTheSamePressure() {
        showOutput(false);
        recordFrames(4, 38, 35);
        for (int i = 0; i < 3; i++) metrics.timings().recordLock(18 * MS, 2 * MS, false);
        advance();
        var window = metrics.controlWindowAfter(0);
        var evaluator = new TrafficPressureEvaluator();
        var requestFast = evaluator.assess(window, null, null, pipeline.snapshot(), 60, 10, now.get());
        assertFalse(requestFast.local());
        var outputFast = evaluator.assess(window, null, null, pipeline.snapshot(), 10, 60, now.get());
        assertEquals(Bottleneck.FRAMEBUFFER_LOCK, outputFast.primary());
        assertTrue(outputFast.traffic().renderStressed());
        assertFalse(outputFast.traffic().decoderStressed());
        assertFalse(outputFast.request());
        assertTrue(outputFast.local());
    }

    @Test public void nativePostAliasesAreNotUiPressure() {
        showOutput(false);
        pipeline.recordGenerationChanged(1, now.get());
        pipeline.recordNativeFrameCommitted(io.github.externalvnc.common.FrameMetadata.trusted(
                1, 1, 1, now.get(), now.get(), true, false, true, 0), 1);
        recordFrames(4, 2, 15);
        for (int i = 0; i < 4; i++) metrics.timings().recordStage(SessionMetrics.Stage.DRAW, 15 * MS);
        advance();
        var window = metrics.controlWindowAfter(0);
        var result = new TrafficPressureEvaluator().assess(window, null, null, pipeline.snapshot(), 60, 60, now.get());
        assertEquals(Bottleneck.NATIVE_PRESENTATION_PRESSURE, result.primary());
        assertFalse(result.evidence().contains(Bottleneck.UI_APPLY_PRESSURE));
        assertFalse(result.evidence().contains(Bottleneck.DRAW_PRESSURE));
        assertTrue(result.local());
        assertFalse(result.request());
    }

    @Test public void nativeNearTargetWithMeasuredFreshDeliveryIsNotRenderPressure() {
        showOutput(false);
        pipeline.recordGenerationChanged(1, now.get());
        pipeline.recordNativeFrameCommitted(io.github.externalvnc.common.FrameMetadata.trusted(
                1, 1, 1, now.get(), now.get(), true, false, true, 0), 1);
        metrics.timings().presentationTarget(60);
        recordFrames(118, 2, 12);
        for (int i = 0; i < 118; i++) {
            metrics.timings().recordStage(SessionMetrics.Stage.DRAW, 12 * MS);
            metrics.timings().recordStage(SessionMetrics.Stage.DECODE_TO_DRAW, 25 * MS);
            metrics.timings().recordStage(SessionMetrics.Stage.PRESENTATION_INTERVAL, 17 * MS);
        }
        advance();
        var window = metrics.controlWindowAfter(0);
        assertTrue(NativePresentationCapacity.proven(window.rates(), window.stages(), pipeline.snapshot()));
        var result = new TrafficPressureEvaluator().assess(window, null, null, pipeline.snapshot(), 60, 60, now.get());
        assertFalse(result.evidence().contains(Bottleneck.NATIVE_PRESENTATION_PRESSURE));
    }

    private void showOutput(boolean switching) {
        pipeline.recordOutputState(FramePipelineProgress.OutputType.PAD, 1, true, switching, now.get());
    }

    private void recordFrames(int count, long decode, long apply) {
        for (int i = 1; i <= count; i++) {
            metrics.received(decode * MS, MS, 1);
            metrics.applied(apply * MS);
            metrics.drawn(1, now.get() + i);
            metrics.decodedRectangle(0, 100, 200, 200, MS, decode * MS);
        }
    }

    private void advance() { now.addAndGet(2 * SECOND); }

    private AdaptivePressurePolicy.Assessment assess(TrafficPressure traffic) {
        return AdaptivePressurePolicy.assess(metrics.snapshot(true), metrics.timings().snapshot(true),
                pipeline.snapshot(), traffic);
    }
}
