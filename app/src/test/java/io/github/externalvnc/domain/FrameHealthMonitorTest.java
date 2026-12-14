package io.github.externalvnc.domain;

import io.github.externalvnc.common.FrameHealthReason;
import io.github.externalvnc.common.FrameHealthState;
import io.github.externalvnc.common.FramePipelineProgress;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.Test;
import static org.junit.Assert.*;

/** Deterministic unit tests for FrameHealthMonitor covering UT-01 through UT-10. */
public class FrameHealthMonitorTest {
    private static final long SEC = TimeUnit.SECONDS.toNanos(1);

    private FramePipelineProgress syncedPipeline(AtomicLong clock) {
        FramePipelineProgress p = new FramePipelineProgress(1L, clock::get);
        p.recordOutputState(FramePipelineProgress.OutputType.PAD, 1L, true, false, 1 * SEC);
        p.recordGenerationChanged(1L, 1 * SEC);
        p.recordValidPixelDecoded(2 * SEC, true, false);
        p.recordValidatedFramePublished(1L, 1L, true, 2 * SEC);
        p.recordFrameEnqueued(1L, 1L, 1, 2 * SEC, 2 * SEC);
        p.recordFrameApplied(1L, 1L, 2 * SEC);
        p.recordFrameDrawn(1L, 1L, 2 * SEC);
        p.recordProtocolMessageCompleted(2 * SEC, true);
        p.recordSocketState(2 * SEC, 2 * SEC, 0L, 0L);
        return p;
    }

    private FrameHealthMonitor.Observation baseObs(FramePipelineProgress.Snapshot snap) {
        return new FrameHealthMonitor.Observation(snap, true, false, false, false,
                false, 0L, 0L, 0L, 0L);
    }

    @Test public void ut01StaticDesktopForThirtyMinutesNeverTriggersFreezeOrProbe() {
        AtomicLong clock = new AtomicLong(1 * SEC);
        FramePipelineProgress p = syncedPipeline(clock);
        FrameHealthMonitor monitor = new FrameHealthMonitor();

        // Fresh pixel change is CURRENT.
        var fresh = monitor.evaluate(5 * SEC, baseObs(p.snapshot(5 * SEC)));
        assertEquals(FrameHealthState.CURRENT, fresh.state());
        assertFalse(fresh.suggestRemoteProbe());

        // Static desktop for 30+ minutes remains IDLE with zero probes.
        for (long sec = 7; sec <= 1810; sec += 10) {
            var res = monitor.evaluate(sec * SEC, baseObs(p.snapshot(sec * SEC)));
            assertEquals("Expected IDLE at " + sec + "s", FrameHealthState.IDLE, res.state());
            assertEquals(FrameHealthReason.STATIC_DESKTOP, res.reason());
            assertFalse(res.suggestRemoteProbe());
        }
    }

    @Test public void ut02PlainMouseMovementDoesNotTriggerRemoteProbe() {
        AtomicLong clock = new AtomicLong(1 * SEC);
        FramePipelineProgress p = syncedPipeline(clock);
        FrameHealthMonitor monitor = new FrameHealthMonitor();

        // Plain mouse move writes socket bytes but never records a meaningful input kind.
        p.recordSocketState(2 * SEC, 20 * SEC, 0L, 0L);
        var res = monitor.evaluate(30 * SEC, baseObs(p.snapshot(30 * SEC)));
        assertEquals(FrameHealthState.IDLE, res.state());
        assertFalse(res.suggestRemoteProbe());
    }

    @Test public void ut03MeaningfulClickWithoutVisualChangeProbesOnceAndDoesNotReconnectDirectly() {
        AtomicLong clock = new AtomicLong(1 * SEC);
        FramePipelineProgress p = syncedPipeline(clock);
        FrameHealthMonitor monitor = new FrameHealthMonitor();

        p.recordMeaningfulInputAccepted(FramePipelineProgress.InputKind.CLICK, 20 * SEC);
        p.recordMeaningfulInputSent(FramePipelineProgress.InputKind.CLICK, 20 * SEC);

        // Before 5s observation window: still IDLE.
        var at4s = monitor.evaluate(24 * SEC, baseObs(p.snapshot(24 * SEC)));
        assertEquals(FrameHealthState.IDLE, at4s.state());
        assertFalse(at4s.suggestRemoteProbe());

        // At 5s: enters SUSPECTED and requests ONE bounded probe (not immediate stall/reconnect).
        var at5s = monitor.evaluate(25 * SEC, baseObs(p.snapshot(25 * SEC)));
        assertEquals(FrameHealthState.SUSPECTED, at5s.state());
        assertEquals(FrameHealthReason.UNANSWERED_MEANINGFUL_INPUT, at5s.reason());
        assertTrue(at5s.suggestRemoteProbe());

        // Once that click burst was already probed and desktop returned alive, it stays IDLE.
        var alreadyProbed = new FrameHealthMonitor.Observation(p.snapshot(40 * SEC), true, false, false, false,
                false, 0L, 0L, 0L, 20 * SEC);
        var settled = monitor.evaluate(40 * SEC, alreadyProbed);
        assertEquals(FrameHealthState.IDLE, settled.state());
        assertFalse(settled.suggestRemoteProbe());
    }

    @Test public void ut04UpstreamAdvancesWhileDownstreamStopsTriggersExactLocalStallState() {
        AtomicLong clock = new AtomicLong(1 * SEC);
        FrameHealthMonitor monitor = new FrameHealthMonitor();

        // 1. Publish lag: published=2, enqueued=1 for >=3s -> PUBLISH_STALLED.
        FramePipelineProgress p1 = syncedPipeline(clock);
        p1.recordValidatedFramePublished(1L, 2L, true, 10 * SEC);
        p1.recordValidatedFramePublished(1L, 3L, true, 12 * SEC); // Additional publishes must not reset lag start.
        var pubStall = monitor.evaluate(13 * SEC, baseObs(p1.snapshot(13 * SEC)));
        assertEquals(FrameHealthState.PUBLISH_STALLED, pubStall.state());
        assertEquals(FrameHealthReason.PUBLISH_LAG, pubStall.reason());

        // 2. Apply lag: enqueued=2..3, applied=1 for >=3s -> APPLY_STALLED.
        FramePipelineProgress p2 = syncedPipeline(clock);
        p2.recordValidatedFramePublished(1L, 2L, true, 10 * SEC);
        p2.recordFrameEnqueued(1L, 2L, 1, 10 * SEC, 10 * SEC);
        p2.recordValidatedFramePublished(1L, 3L, true, 12 * SEC);
        p2.recordFrameEnqueued(1L, 3L, 2, 10 * SEC, 12 * SEC);
        var applyStall = monitor.evaluate(13 * SEC, baseObs(p2.snapshot(13 * SEC)));
        assertEquals(FrameHealthState.APPLY_STALLED, applyStall.state());
        assertEquals(FrameHealthReason.APPLY_LAG, applyStall.reason());

        // 3. Draw lag: applied=2..3, drawn=1 for >=3s -> DRAW_STALLED.
        FramePipelineProgress p3 = syncedPipeline(clock);
        p3.recordValidatedFramePublished(1L, 2L, true, 10 * SEC);
        p3.recordFrameEnqueued(1L, 2L, 1, 10 * SEC, 10 * SEC);
        p3.recordFrameApplied(1L, 2L, 10 * SEC);
        p3.recordValidatedFramePublished(1L, 3L, true, 12 * SEC);
        p3.recordFrameEnqueued(1L, 3L, 1, 12 * SEC, 12 * SEC);
        p3.recordFrameApplied(1L, 3L, 12 * SEC);
        var drawStall = monitor.evaluate(13 * SEC, baseObs(p3.snapshot(13 * SEC)));
        assertEquals(FrameHealthState.DRAW_STALLED, drawStall.state());
        assertEquals(FrameHealthReason.DRAW_LAG, drawStall.reason());
    }

    @Test public void aScheduledPresentationIsHealthyUntilItIsOverdueAndTheReaderHasStopped() {
        AtomicLong clock = new AtomicLong(SEC);
        var pipeline = syncedPipeline(clock);
        var monitor = new FrameHealthMonitor();
        pipeline.recordTrustedFrameDecoded(1, 2, true, 8 * SEC);
        pipeline.recordValidPixelDecoded(8 * SEC, true, false);
        pipeline.recordPendingPixels(1, 512, 8 * SEC);
        pipeline.recordPresentationDue(9 * SEC);
        assertNotEquals(FrameHealthState.PUBLISH_STALLED, monitor.evaluate(8 * SEC,
                baseObs(pipeline.snapshot(8 * SEC))).state());
        assertNotEquals(FrameHealthState.PUBLISH_STALLED, monitor.evaluate(11 * SEC,
                baseObs(pipeline.snapshot(11 * SEC))).state());
        pipeline.recordMessageStarted(11 * SEC);
        pipeline.recordSocketState(11 * SEC, 0, 11 * SEC, 0);
        assertNotEquals(FrameHealthState.PUBLISH_STALLED, monitor.evaluate(12 * SEC,
                baseObs(pipeline.snapshot(12 * SEC))).state());
        pipeline.recordProtocolMessageCompleted(12 * SEC, true);
        var overdue = monitor.evaluate(12 * SEC, baseObs(pipeline.snapshot(12 * SEC)));
        assertEquals(FrameHealthState.PUBLISH_STALLED, overdue.state());
        assertEquals(FrameHealthReason.PUBLISH_LAG, overdue.reason());
        pipeline.recordValidatedFramePublished(1, 2, true, 12 * SEC);
        pipeline.recordFrameEnqueued(1, 2, 1, 12 * SEC, 12 * SEC);
        pipeline.recordFrameApplied(1, 2, 12 * SEC);
        pipeline.recordFrameDrawn(1, 2, 12 * SEC);
        assertNotEquals(FrameHealthState.PUBLISH_STALLED, monitor.evaluate(15 * SEC,
                baseObs(pipeline.snapshot(15 * SEC))).state());
    }

    @Test public void ut05SinglePendingUndrawnFrameDetectsDrawStallWithoutThreeFrameThreshold() {
        AtomicLong clock = new AtomicLong(1 * SEC);
        FramePipelineProgress p = new FramePipelineProgress(1L, clock::get);
        p.recordOutputState(FramePipelineProgress.OutputType.PAD, 1L, true, false, 1 * SEC);
        p.recordGenerationChanged(1L, 1 * SEC);
        p.recordValidPixelDecoded(5 * SEC, true, false);
        p.recordValidatedFramePublished(1L, 1L, true, 5 * SEC);
        p.recordFrameEnqueued(1L, 1L, 1, 5 * SEC, 5 * SEC);
        p.recordFrameApplied(1L, 1L, 5 * SEC);
        // Only ONE frame ever applied; drawnSequence stays 0.
        FrameHealthMonitor monitor = new FrameHealthMonitor();

        assertNotEquals(FrameHealthState.DRAW_STALLED,
                monitor.evaluate(7 * SEC, baseObs(p.snapshot(7 * SEC))).state());
        var at3s = monitor.evaluate(8 * SEC, baseObs(p.snapshot(8 * SEC)));
        assertEquals(FrameHealthState.DRAW_STALLED, at3s.state());
        assertEquals(FrameHealthReason.DRAW_LAG, at3s.reason());
    }

    @Test public void ut06MvsQuantizationUpdateDoesNotCountAsValidPixelsOrConfirmRecovery() {
        AtomicLong clock = new AtomicLong(1 * SEC);
        FramePipelineProgress p = new FramePipelineProgress(1L, clock::get);
        p.recordOutputState(FramePipelineProgress.OutputType.PAD, 1L, true, false, 1 * SEC);
        p.recordGenerationChanged(1L, 1 * SEC);
        p.recordMvsStateUpdate(4 * SEC);
        p.recordProtocolMessageCompleted(4 * SEC, true);
        FrameHealthMonitor monitor = new FrameHealthMonitor();

        // Still WAITING_SEED despite MVS QuantizationUpdate.
        var waiting = monitor.evaluate(5 * SEC, new FrameHealthMonitor.Observation(
                p.snapshot(5 * SEC), true, false, false, false, false, 0L, 0L, 1 * SEC, 0L));
        assertEquals(FrameHealthState.WAITING_SEED, waiting.state());

        // During remote probe, receiving ONLY MVS QuantizationUpdate still times out as NON_PIXEL_ONLY_TRAFFIC.
        p.recordMvsStateUpdate(12 * SEC);
        p.recordProtocolMessageCompleted(12 * SEC, true);
        var stalled = monitor.evaluate(16 * SEC, new FrameHealthMonitor.Observation(
                p.snapshot(16 * SEC), true, false, false, false, true, 5 * SEC, 0L, 1 * SEC, 0L));
        assertEquals(FrameHealthState.RECEIVE_STALLED, stalled.state());
        assertEquals(FrameHealthReason.NON_PIXEL_ONLY_TRAFFIC, stalled.reason());
    }

    @Test public void ut07MvsAllSkipDoesNotCountAsActualPixelChange() {
        AtomicLong clock = new AtomicLong(1 * SEC);
        FramePipelineProgress p = syncedPipeline(clock);
        FrameHealthMonitor monitor = new FrameHealthMonitor();

        // Meaningful input at t=10s; server sends MVS Partial All-Skip (FramebufferUpdate completed, no pixel change).
        p.recordMeaningfulInputSent(FramePipelineProgress.InputKind.KEY, 10 * SEC);
        p.recordProtocolMessageCompleted(12 * SEC, true);

        // At t=15s, All-Skip did NOT clear unanswered meaningful input -> enters SUSPECTED.
        var suspected = monitor.evaluate(15 * SEC, baseObs(p.snapshot(15 * SEC)));
        assertEquals(FrameHealthState.SUSPECTED, suspected.state());
        assertTrue(suspected.suggestRemoteProbe());

        // On static desktop without unanswered input, All-Skip stays peacefully IDLE.
        FramePipelineProgress idle = syncedPipeline(clock);
        idle.recordProtocolMessageCompleted(30 * SEC, true);
        var staticRes = monitor.evaluate(35 * SEC, baseObs(idle.snapshot(35 * SEC)));
        assertEquals(FrameHealthState.IDLE, staticRes.state());
        assertFalse(staticRes.suggestRemoteProbe());
    }

    @Test public void ut08LargeMessageActivelyReadingNeverTriggersFalseStallAndMarksSlowAt60s() {
        AtomicLong clock = new AtomicLong(1 * SEC);
        FramePipelineProgress p = syncedPipeline(clock);
        FrameHealthMonitor monitor = new FrameHealthMonitor();

        p.recordMeaningfulInputSent(FramePipelineProgress.InputKind.CLICK, 10 * SEC);
        p.recordMessageStarted(11 * SEC);
        // Active probe sent at 10s, now 25s (>10s), but bytes are actively streaming at t=24s.
        p.recordSocketState(24 * SEC, 10 * SEC, 24 * SEC, 0L);
        var reading = monitor.evaluate(25 * SEC, new FrameHealthMonitor.Observation(
                p.snapshot(25 * SEC), true, false, false, false, true, 10 * SEC, 2 * SEC, 0L, 0L));
        assertEquals(FrameHealthState.CURRENT, reading.state());
        assertEquals(FrameHealthReason.LARGE_MESSAGE_READING, reading.reason());
        assertFalse(reading.suggestRemoteProbe());

        // Continuous reading for 60s transitions to DECODE_SLOW rather than RECEIVE_STALLED.
        p.recordSocketState(71 * SEC, 10 * SEC, 71 * SEC, 0L);
        var slow = monitor.evaluate(72 * SEC, new FrameHealthMonitor.Observation(
                p.snapshot(72 * SEC), true, false, false, false, true, 10 * SEC, 2 * SEC, 0L, 0L));
        assertEquals(FrameHealthState.DECODE_SLOW, slow.state());
        assertEquals(FrameHealthReason.LARGE_MESSAGE_READING, slow.reason());
    }

    @Test public void unblockedReaderWithoutProgressCannotHideOverduePresentation() {
        var pipeline = syncedPipeline(new AtomicLong(SEC));
        var monitor = new FrameHealthMonitor();
        pipeline.recordTrustedFrameDecoded(1, 2, true, 8 * SEC);
        pipeline.recordPendingPixels(1, 512, 8 * SEC);
        pipeline.recordPresentationDue(9 * SEC);
        pipeline.recordMessageStarted(10 * SEC);
        pipeline.recordSocketState(10 * SEC, 0, 0, 0);
        assertNotEquals(FrameHealthState.PUBLISH_STALLED,
                monitor.evaluate(24 * SEC, baseObs(pipeline.snapshot(24 * SEC))).state());
        assertEquals(FrameHealthState.PUBLISH_STALLED,
                monitor.evaluate(25 * SEC, baseObs(pipeline.snapshot(25 * SEC))).state());
    }

    @Test public void ut09BackgroundedOutputSuspendsDrawStallDetection() {
        AtomicLong clock = new AtomicLong(1 * SEC);
        FramePipelineProgress p = syncedPipeline(clock);
        p.recordValidatedFramePublished(1L, 2L, true, 10 * SEC);
        p.recordFrameEnqueued(1L, 2L, 1, 10 * SEC, 10 * SEC);
        p.recordFrameApplied(1L, 2L, 10 * SEC);
        p.recordOutputVisible(false, 11 * SEC);

        FrameHealthMonitor monitor = new FrameHealthMonitor();
        var bg = monitor.evaluate(20 * SEC, baseObs(p.snapshot(20 * SEC)));
        assertEquals(FrameHealthState.SUSPENDED, bg.state());
        assertEquals(FrameHealthReason.OUTPUT_BACKGROUNDED, bg.reason());
    }

    @Test public void ut10OutputSwitchingSuspendsDetectionDuringTransitionAndGraceWindow() {
        AtomicLong clock = new AtomicLong(1 * SEC);
        FramePipelineProgress p = syncedPipeline(clock);
        p.recordValidatedFramePublished(1L, 2L, true, 10 * SEC);
        p.recordFrameEnqueued(1L, 2L, 1, 10 * SEC, 10 * SEC);
        p.recordFrameApplied(1L, 2L, 10 * SEC);
        p.recordOutputState(FramePipelineProgress.OutputType.HDMI, 2L, true, true, 12 * SEC);

        FrameHealthMonitor monitor = new FrameHealthMonitor();
        var switching = monitor.evaluate(15 * SEC, baseObs(p.snapshot(15 * SEC)));
        assertEquals(FrameHealthState.SUSPENDED, switching.state());
        assertEquals(FrameHealthReason.OUTPUT_SWITCHING, switching.reason());

        // Grace window after switching finishes still suppresses immediate false positive.
        p.recordOutputState(FramePipelineProgress.OutputType.HDMI, 2L, true, false, 16 * SEC);
        var grace = monitor.evaluate(17 * SEC, baseObs(p.snapshot(17 * SEC)));
        assertEquals(FrameHealthState.SUSPENDED, grace.state());
        assertEquals(FrameHealthReason.OUTPUT_SWITCHING, grace.reason());

        // After 3s past output change with still no draw, DRAW_STALLED triggers accurately.
        var stalled = monitor.evaluate(19 * SEC, baseObs(p.snapshot(19 * SEC)));
        assertEquals(FrameHealthState.DRAW_STALLED, stalled.state());
    }

    @Test public void remoteProbeDistinguishesSilenceMetadataTrafficAndAppliedPixels() {
        AtomicLong clock = new AtomicLong(10 * SEC);
        var monitor = new FrameHealthMonitor(null);
        assertEquals(FrameHealthReason.WAITING_INITIAL_SEED, monitor.evaluate(clock.get(), null).reason());
        assertEquals(FrameHealthReason.WAITING_INITIAL_SEED, monitor.evaluate(clock.get(),
                new FrameHealthMonitor.Observation(null, true, false, false, false,
                        false, 0, 0, 0, 0)).reason());
        var pipe = syncedPipeline(clock);
        var snap = pipe.snapshot(10 * SEC);
        assertEquals(FrameHealthState.WAITING_SEED, monitor.evaluate(10 * SEC,
                new FrameHealthMonitor.Observation(snap, false, false, false, false, false, 0, 0, 0, 0)).state());
        assertEquals(FrameHealthState.RECOVERING, monitor.evaluate(10 * SEC,
                new FrameHealthMonitor.Observation(snap, true, true, false, false, false, 0, 0, 0, 0)).state());
        assertEquals(FrameHealthState.RECOVERY_EXHAUSTED, monitor.evaluate(10 * SEC,
                new FrameHealthMonitor.Observation(snap, true, false, true, false, false, 0, 0, 0, 0)).state());

        assertEquals(FrameHealthReason.PIXEL_PROGRESS_MISSING,
                monitor.evaluate(9 * SEC, remoteProbe(pipe, 9 * SEC, 10 * SEC)).reason());
        assertEquals(FrameHealthReason.PIXEL_PROGRESS_MISSING,
                monitor.evaluate(12 * SEC, remoteProbe(pipe, 12 * SEC, 10 * SEC)).reason());
        assertEquals(FrameHealthReason.REMOTE_REFRESH_TIMED_OUT,
                monitor.evaluate(20 * SEC, remoteProbe(pipe, 20 * SEC, 10 * SEC)).reason());
        pipe.recordMvsStateUpdate(17 * SEC);
        assertEquals(FrameHealthReason.NON_PIXEL_ONLY_TRAFFIC,
                monitor.evaluate(20 * SEC, remoteProbe(pipe, 20 * SEC, 10 * SEC)).reason());
        pipe = syncedPipeline(clock);
        pipe.recordSocketState(17 * SEC, 10 * SEC, 0, 0);
        assertEquals(FrameHealthReason.NON_PIXEL_ONLY_TRAFFIC,
                monitor.evaluate(20 * SEC, remoteProbe(pipe, 20 * SEC, 10 * SEC)).reason());
        pipe.recordValidPixelDecoded(19 * SEC, true, false);
        assertEquals(FrameHealthState.CURRENT,
                monitor.evaluate(20 * SEC, remoteProbe(pipe, 20 * SEC, 10 * SEC)).state());
        assertEquals(FrameHealthState.CURRENT,
                monitor.evaluate(20 * SEC, remoteProbe(pipe, 20 * SEC, 0)).state());
    }

    @Test public void seedProbeAndLocalLagUseIndependentDeadlines() {
        AtomicLong clock = new AtomicLong(10 * SEC);
        var monitor = new FrameHealthMonitor();
        var pipe = syncedPipeline(clock);
        pipe.recordGenerationChanged(2, 7 * SEC);
        var pending = new FrameHealthMonitor.Observation(pipe.snapshot(17 * SEC), true, false, false,
                false, false, 0, 0, 7 * SEC, 0);
        assertTrue(monitor.evaluate(17 * SEC, pending).suggestRemoteProbe());
        pipe.recordMessageStarted(16 * SEC);
        var activeRead = new FrameHealthMonitor.Observation(pipe.snapshot(17 * SEC), true, false, false,
                false, false, 0, 0, 7 * SEC, 0);
        assertEquals(FrameHealthReason.LARGE_MESSAGE_READING, monitor.evaluate(17 * SEC, activeRead).reason());
        pipe.recordSocketState(18 * SEC, 0, 18 * SEC, 0);
        assertEquals(FrameHealthReason.REMOTE_REFRESH_TIMED_OUT,
                monitor.evaluate(35 * SEC, remoteProbe(pipe, 35 * SEC, 20 * SEC)).reason());

        pipe = syncedPipeline(clock);
        pipe.recordValidatedFramePublished(1, 2, true, 19 * SEC);
        assertNotEquals(FrameHealthState.PUBLISH_STALLED, monitor.evaluate(20 * SEC, baseObs(pipe.snapshot(20 * SEC))).state());
        pipe.recordFrameEnqueued(1, 2, 1, 19 * SEC, 19 * SEC);
        assertNotEquals(FrameHealthState.APPLY_STALLED, monitor.evaluate(20 * SEC, baseObs(pipe.snapshot(20 * SEC))).state());
        pipe.recordMeaningfulInputSent(FramePipelineProgress.InputKind.KEY, 18 * SEC);
        pipe.recordValidPixelDecoded(19 * SEC, true, false);
        assertFalse(monitor.evaluate(20 * SEC, baseObs(pipe.snapshot(20 * SEC))).suggestRemoteProbe());
    }

    private static FrameHealthMonitor.Observation remoteProbe(FramePipelineProgress pipe, long now, long sentAt) {
        return new FrameHealthMonitor.Observation(pipe.snapshot(now), true, false, false,
                false, true, sentAt, 2 * SEC, 7 * SEC, 0);
    }

    @Test public void appleWakeAfterLongSilenceProbesEarlyButIdleDoesNot() {
        AtomicLong clock = new AtomicLong(SEC);
        var p = syncedPipeline(clock);
        p.setServerPush(true);
        var monitor = new FrameHealthMonitor();
        assertFalse(monitor.evaluate(600 * SEC, baseObs(p.snapshot(600 * SEC))).suggestRemoteProbe());
        p.recordMeaningfulInputSent(FramePipelineProgress.InputKind.KEY, 600 * SEC);
        assertFalse(monitor.evaluate(600 * SEC + SEC / 2,
                baseObs(p.snapshot(600 * SEC + SEC / 2))).suggestRemoteProbe());
        assertTrue(monitor.evaluate(601 * SEC, baseObs(p.snapshot(601 * SEC))).suggestRemoteProbe());
        p.recordValidPixelDecoded(601 * SEC, true, false);
        assertFalse(monitor.evaluate(602 * SEC, baseObs(p.snapshot(602 * SEC))).suggestRemoteProbe());
    }

    @Test public void appleKeepalivesCannotMaskAStaleLockScreen() {
        var p = syncedPipeline(new AtomicLong(SEC));
        p.setServerPush(true);
        var monitor = new FrameHealthMonitor();
        p.recordProtocolMessageCompleted(599 * SEC, false);
        p.recordMeaningfulInputSent(FramePipelineProgress.InputKind.KEY, 600 * SEC);
        p.recordProtocolMessageCompleted(601 * SEC, true);
        assertTrue(monitor.evaluate(601 * SEC, baseObs(p.snapshot(601 * SEC))).suggestRemoteProbe());
        p.recordValidPixelDecoded(602 * SEC, true, false);
        assertFalse(monitor.evaluate(603 * SEC, baseObs(p.snapshot(603 * SEC))).suggestRemoteProbe());
    }

    @Test public void appleStartupContinuousInputDoesNotPostponeProbe() {
        AtomicLong clock = new AtomicLong(SEC);
        var p = syncedPipeline(clock);
        p.setServerPush(true);
        p.recordMeaningfulInputSent(FramePipelineProgress.InputKind.KEY, 10 * SEC);
        p.recordMeaningfulInputSent(FramePipelineProgress.InputKind.KEY, 10 * SEC + SEC / 2);
        var monitor = new FrameHealthMonitor();
        assertTrue(monitor.evaluate(11 * SEC, baseObs(p.snapshot(11 * SEC))).suggestRemoteProbe());
        p.recordMeaningfulInputSent(FramePipelineProgress.InputKind.KEY, 12 * SEC);
        var alreadyProbed = new FrameHealthMonitor.Observation(p.snapshot(13 * SEC), true, false, false,
                false, false, 0L, 0L, 0L, 10 * SEC + SEC / 2);
        assertFalse(monitor.evaluate(13 * SEC, alreadyProbed).suggestRemoteProbe());
        p.recordValidPixelDecoded(13 * SEC, true, false);
        assertFalse(monitor.evaluate(14 * SEC, baseObs(p.snapshot(14 * SEC))).suggestRemoteProbe());
        p.recordMeaningfulInputSent(FramePipelineProgress.InputKind.KEY, 14 * SEC);
        assertTrue(monitor.evaluate(15 * SEC, baseObs(p.snapshot(15 * SEC))).suggestRemoteProbe());
    }

    @Test public void noDamageNativeCommitIsNotAnOverduePublication() {
        AtomicLong clock = new AtomicLong(SEC);
        var p = syncedPipeline(clock);
        p.recordNativeFrameCommitted(io.github.externalvnc.common.FrameMetadata.trusted(1, 1, 2,
                3 * SEC, 3 * SEC, true, false, true, 0), 2);
        p.recordValidatedFramePublished(1, 2, true, 3 * SEC);
        p.recordFrameDrawn(1, 2, 3 * SEC);
        p.recordNativeFrameCommitted(io.github.externalvnc.common.FrameMetadata.trusted(1, 1, 3,
                4 * SEC, 4 * SEC, true, false, true, 0), 3, false);
        p.recordPresentationDue(4 * SEC);
        var a = new FrameHealthMonitor().evaluate(10 * SEC, baseObs(p.snapshot(10 * SEC)));
        assertNotEquals(FrameHealthState.PUBLISH_STALLED, a.state());
    }

}
