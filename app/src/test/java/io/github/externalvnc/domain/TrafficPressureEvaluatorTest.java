package io.github.externalvnc.domain;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import io.github.externalvnc.common.EncodingStatistics;
import io.github.externalvnc.common.FramePipelineProgress;
import io.github.externalvnc.common.SessionMetrics;
import io.github.externalvnc.common.TrafficPressure;
import io.github.externalvnc.common.TrafficPressure.Level;
import io.github.externalvnc.common.TrafficPressure.Type;
import io.github.externalvnc.common.TrafficPressureReason;
import io.github.externalvnc.common.TransportProgress;
import java.util.Collections;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.Test;

/**
 * Deterministic unit tests for FR-04 multi-dimensional TrafficPressureEvaluator (UT-11 through UT-20).
 */
public class TrafficPressureEvaluatorTest {
    private static final long SEC = TimeUnit.SECONDS.toNanos(1);

    private static SessionMetrics.Sample sample(long rxBytes, int received, int applied, int collapsed,
                                                int renderPeak, long renderAgeMs, int inputDepth,
                                                int inputPeak, long inputAgeMs, long firstByteP90,
                                                long decodeP90, long decodeP95, long applyP90,
                                                long inputWaitP90, long inputWaitP95) {
        return new SessionMetrics.Sample(2 * SEC, rxBytes, 0L, received, applied, applied,
                received, 0, collapsed, 50, inputDepth, inputPeak, renderPeak, renderAgeMs,
                inputDepth, inputAgeMs, firstByteP90, decodeP90, applyP90, inputWaitP90,
                inputWaitP95, 2L, renderPeak, renderAgeMs, decodeP90, decodeP95, applyP90, applyP90, inputWaitP90);
    }

    private static EncodingStatistics encWithDecodeP95(long p95Ms) {
        return new EncodingStatistics(Collections.emptyList(), 16, "ZRLE", false, false,
                10.0, 0.9, p95Ms, p95Ms, 1000L, 100L, 0.1f, 0.2f, 0, null);
    }

    @Test public void ut11_staticDesktopNeverTriggersNetworkPressure() {
        TrafficPressureEvaluator eval = new TrafficPressureEvaluator();
        SessionMetrics.Sample idle = sample(0L, 0, 0, 0, 0, 0, 0, 0, 0, -1, -1, -1, -1, -1, -1);
        TrafficPressure p = eval.evaluate(idle, null, null, null, 30, 10 * SEC);
        assertEquals(Type.NONE, p.type());
        assertEquals(Level.NORMAL, p.level());
        assertEquals(TrafficPressureReason.STATIC_OR_IDLE, p.primaryReason());
        assertFalse(p.isStressed());
    }

    @Test public void ut12_lowRxMbpsFromHighCompressionNeverFalselyFlagsNetworkCongestion() {
        TrafficPressureEvaluator eval = new TrafficPressureEvaluator();
        // Tiny 0.08 Mbps RX (20 KB in 2s) from efficient ZRLE/MVS encoding with fast decode/apply
        SessionMetrics.Sample efficient = sample(20_000L, 20, 20, 0, 1, 5, 0, 1, 0, 8, 5, 6, 4, 2, 3);
        TrafficPressure p = eval.evaluate(efficient, encWithDecodeP95(6L),
                new TransportProgress(10, 10, 10, -1, -1, -1), null, 30, 10 * SEC);
        assertEquals(Type.NONE, p.type());
        assertEquals(Level.NORMAL, p.level());
        assertFalse(p.networkStressed());
    }

    @Test public void ut13_largeRectangleActivelyReceivingClassifiesAsNetworkPressure() {
        TrafficPressureEvaluator eval = new TrafficPressureEvaluator();
        AtomicLong now = new AtomicLong(10 * SEC);
        FramePipelineProgress pipe = new FramePipelineProgress(1L, now::get);
        pipe.rectangleProgress().start(16, 3840, 2160, 4_000_000L, now.get());
        now.addAndGet(2 * SEC);
        pipe.rectangleProgress().payloadConsumed(400_000L, now.get()); // ~200 KB/s, ~18s remaining!

        SessionMetrics.Sample s = sample(400_000L, 0, 0, 0, 0, 0, 0, 0, 0, -1, -1, -1, -1, -1, -1);
        TrafficPressure p = eval.evaluate(s, null, new TransportProgress(50, 2000, 2000, 2000, -1, -1),
                pipe.snapshot(now.get()), 20, now.get());
        assertEquals(Type.NETWORK_PRESSURE, p.type());
        assertTrue(p.networkStressed());
        assertTrue(p.level().atLeast(Level.SEVERE));
        assertEquals(TrafficPressureReason.LARGE_RECTANGLE_RECEIVING, p.primaryReason());
    }

    @Test public void ut14_prolongedMicroProgressTrickleFlagsCriticalNetworkPressure() {
        TrafficPressureEvaluator eval = new TrafficPressureEvaluator();
        AtomicLong now = new AtomicLong(10 * SEC);
        FramePipelineProgress pipe = new FramePipelineProgress(1L, now::get);
        pipe.rectangleProgress().start(0, 1920, 1080, 4_000_000L, now.get());
        now.addAndGet(18 * SEC);
        pipe.rectangleProgress().payloadConsumed(128L, now.get()); // ~7 B/s micro-progress

        SessionMetrics.Sample s = sample(128L, 0, 0, 0, 0, 0, 0, 0, 0, -1, -1, -1, -1, -1, -1);
        TrafficPressure p = eval.evaluate(s, null, null, pipe.snapshot(now.get()), 20, now.get());
        assertEquals(Type.NETWORK_PRESSURE, p.type());
        assertEquals(Level.CRITICAL, p.level());
        assertEquals(TrafficPressureReason.MICRO_PROGRESS_TRICKLE, p.primaryReason());
        assertTrue("CRITICAL pressure confirms immediately", p.degradeConfirmed());
    }

    @Test public void ut15_pureDecoderHighLatencyClassifiesAsDecoderPressure() {
        TrafficPressureEvaluator eval = new TrafficPressureEvaluator();
        SessionMetrics.Sample s = sample(200_000L, 10, 10, 0, 1, 5, 0, 1, 0, 5, 140, 150, 5, 2, 3);
        TrafficPressure p = eval.evaluate(s, encWithDecodeP95(140L),
                new TransportProgress(10, 10, 10, -1, -1, -1), null, 30, 10 * SEC);
        assertEquals(Type.DECODER_PRESSURE, p.type());
        assertEquals(Level.SEVERE, p.level());
        assertTrue(p.decoderStressed());
        assertFalse(p.networkStressed());
    }

    @Test public void ut16_localRenderBacklogClassifiesAsRenderPressure() {
        TrafficPressureEvaluator eval = new TrafficPressureEvaluator();
        SessionMetrics.Sample s = sample(100_000L, 20, 15, 2, 4, 250, 0, 1, 0, 5, 5, 5, 10, 2, 3);
        TrafficPressure p = eval.evaluate(s, encWithDecodeP95(5L),
                new TransportProgress(10, 10, 10, -1, -1, -1), null, 30, 10 * SEC);
        assertEquals(Type.RENDER_PRESSURE, p.type());
        assertEquals(Level.SEVERE, p.level());
        assertTrue(p.renderStressed());
        assertFalse(p.networkStressed());
    }

    @Test public void ut17_inputQueueBacklogClassifiesAsInputPressure() {
        TrafficPressureEvaluator eval = new TrafficPressureEvaluator();
        SessionMetrics.Sample s = sample(50_000L, 10, 10, 0, 1, 5, 20, 70, 350, 5, 5, 5, 5, 250, 350);
        TrafficPressure p = eval.evaluate(s, encWithDecodeP95(5L),
                new TransportProgress(10, 10, 10, -1, -1, -1), null, 30, 10 * SEC);
        assertEquals(Type.INPUT_PRESSURE, p.type());
        assertEquals(Level.SEVERE, p.level());
        assertTrue(p.inputStressed());
    }

    @Test public void ut18_multipleSimultaneousDimensionsClassifyAsMixedPressure() {
        TrafficPressureEvaluator eval = new TrafficPressureEvaluator();
        SessionMetrics.Sample s = sample(200_000L, 10, 10, 1, 3, 220, 10, 65, 250, 600, 130, 140, 10, 200, 260);
        TrafficPressure p = eval.evaluate(s, encWithDecodeP95(140L),
                new TransportProgress(10, 10, 10, 1000, -1, -1), null, 30, 10 * SEC);
        assertEquals(Type.MIXED_PRESSURE, p.type());
        assertTrue(p.networkStressed() && p.decoderStressed() && p.renderStressed() && p.inputStressed());
        assertEquals(TrafficPressureReason.MULTI_DIMENSION_STRESS, p.primaryReason());
    }

    @Test public void ut19And20_consecutiveConfirmationBeforeDegradeAndStableWindowBeforeUpgrade() {
        TrafficPressureEvaluator eval = new TrafficPressureEvaluator();
        SessionMetrics.Sample stressed = sample(200_000L, 10, 10, 0, 1, 5, 0, 1, 0, 5, 80, 80, 5, 2, 3);
        SessionMetrics.Sample calm = sample(100_000L, 20, 20, 0, 1, 5, 0, 1, 0, 5, 5, 5, 4, 2, 3);

        // Window 1 stressed -> NOT confirmed yet (requires 2 consecutive windows)
        TrafficPressure w1 = eval.evaluate(stressed, encWithDecodeP95(80L), null, null, 20, 10 * SEC);
        assertTrue(w1.isStressed());
        assertEquals(1, w1.consecutiveStressedWindows());
        assertFalse(w1.degradeConfirmed());

        // Window 2 stressed -> confirmed!
        TrafficPressure w2 = eval.evaluate(stressed, encWithDecodeP95(80L), null, null, 20, 12 * SEC);
        assertEquals(2, w2.consecutiveStressedWindows());
        assertTrue(w2.degradeConfirmed());

        // Stable windows reset stressed count; requires BOTH >= 5 windows AND >= 40s sustained stability (UT-20)
        long t = 14 * SEC;
        TrafficPressure last = null;
        for (int i = 0; i < 4; i++) {
            last = eval.evaluate(calm, encWithDecodeP95(5L), null, null, 20, t);
            assertFalse("Must not upgrade before 5 windows & 40s stability", last.upgradeReady());
            t += 2 * SEC;
        }
        // 5th window at +8s (< 40s) -> still not ready
        last = eval.evaluate(calm, encWithDecodeP95(5L), null, null, 20, t);
        assertEquals(5, last.consecutiveStableWindows());
        assertFalse(last.upgradeReady());

        // After 40s sustained stability -> upgradeReady!
        last = eval.evaluate(calm, encWithDecodeP95(5L), null, null, 20, 14 * SEC + 41 * SEC);
        assertTrue(last.upgradeReady());
    }

    @Test public void delayedFirstByteClassifiesCurrentNetworkPressureWithoutDecoderPressure() {
        assertEquals(TrafficPressureReason.INSUFFICIENT_SAMPLES,
                new TrafficPressureEvaluator(null).evaluate(null, null, null, null, 30, SEC).primaryReason());
        for (int millis : new int[]{300, 750, 1600}) {
            var measurements = sample(50_000, 4, 4, 0, 0, 0, 0, 0, 0, millis, 4, 4, 5, -1, -1);
            var pressure = new TrafficPressureEvaluator().evaluate(measurements, null, null, null, 30, 10 * SEC);
            assertEquals(Type.NETWORK_PRESSURE, pressure.type());
            assertEquals(millis >= 1500 ? Level.SEVERE : millis >= 500 ? Level.MODERATE : Level.LIGHT,
                    pressure.level());
            assertFalse(pressure.decoderStressed());
        }
    }

    @Test public void ageAloneCanSignalLocalQueuePressure() {
        var render = sample(50_000, 5, 3, 0, 4, 250, 0, 0, 0, 3, 4, 4, 5, 1, 1);
        var pressure = new TrafficPressureEvaluator().evaluate(render, null, null, null, 30, 10 * SEC);
        assertEquals(Type.RENDER_PRESSURE, pressure.type());
        var input = sample(50_000, 5, 5, 0, 0, 0, 1, 1, 40, 3, 4, 4, 5, 180, 180);
        pressure = new TrafficPressureEvaluator().evaluate(input, null, null, null, 30, 10 * SEC);
        assertEquals(Type.INPUT_PRESSURE, pressure.type());
        var queued = sample(50_000, 5, 5, 0, 0, 0, 1, 1, 40, 3, 4, 4, 5, 110, 110);
        pressure = new TrafficPressureEvaluator().evaluate(queued, null, null, null, 30, 10 * SEC);
        assertEquals(Type.INPUT_PRESSURE, pressure.type());
    }
    @Test public void slowReaderIsOnlyPressureWhenSocketProgressAndRectangleTimingSupportIt() {
        var active = sample(64_000, 1, 1, 0, 0, 0, 0, 0, 0, -1, 5, 5, 5, -1, -1);
        var idle = sample(0, 0, 0, 0, 0, 0, 0, 0, 0, -1, -1, -1, -1, -1, -1);
        var pipe = new FramePipelineProgress(1, () -> SEC);
        pipe.rectangleProgress().start(16, 1024, 768, 90_000L, SEC);
        pipe.rectangleProgress().payloadConsumed(40_000L, SEC + 300_000_000L);
        var snapshot = pipe.snapshot(SEC + 300_000_000L);
        var reader = new TransportProgress(1, 25, 25, 300, -1, -1);
        var result = new TrafficPressureEvaluator().evaluate(active, null, reader, snapshot, 30, 2 * SEC);
        assertEquals(TrafficPressureReason.LARGE_RECTANGLE_RECEIVING, result.primaryReason());
        assertEquals(Level.LIGHT, result.level());
        assertEquals(TrafficPressureReason.SLOW_NETWORK_PROGRESS,
                new TrafficPressureEvaluator().evaluate(active, null, reader, null, 30, 2 * SEC).primaryReason());
        assertFalse(new TrafficPressureEvaluator().evaluate(idle, null, reader, null, 30, 2 * SEC).isStressed());

        var waiting = pipe.snapshot(SEC + 100_000_000L);
        assertFalse(new TrafficPressureEvaluator().evaluate(idle, null, null, waiting, 30, 2 * SEC).isStressed());
        assertFalse(new TrafficPressureEvaluator().evaluate(active, encWithDecodeP95(220), null,
                null, 30, 2 * SEC).decoderStressed());
    }
}
