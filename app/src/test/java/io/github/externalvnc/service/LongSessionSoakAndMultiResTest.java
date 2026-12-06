package io.github.externalvnc.service;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import io.github.externalvnc.common.DisplayScopeStatus;
import io.github.externalvnc.common.EncodingCapabilities;
import io.github.externalvnc.common.EncodingMode;
import io.github.externalvnc.common.FrameHealthState;
import io.github.externalvnc.common.FramePipelineProgress;
import io.github.externalvnc.common.QualityMode;
import io.github.externalvnc.common.QualitySettings;
import io.github.externalvnc.common.RemoteDisplay;
import io.github.externalvnc.common.SessionMetrics;
import io.github.externalvnc.common.TrafficControlMode.ApplePushStatus;
import io.github.externalvnc.common.TrafficControlPreferences;
import io.github.externalvnc.common.TrafficEstimate;
import io.github.externalvnc.domain.AdaptiveTrafficController;
import io.github.externalvnc.domain.DisplayScopeController;
import io.github.externalvnc.domain.FrameHealthMonitor;
import io.github.externalvnc.domain.TrafficEstimator;
import io.github.externalvnc.repo.manager.rfb.FramebufferState;
import io.github.externalvnc.repo.manager.rfb.codec.DecodeContext;
import io.github.externalvnc.repo.manager.rfb.codec.DecodeResult;
import io.github.externalvnc.repo.manager.rfb.codec.EncodingId;
import io.github.externalvnc.repo.manager.rfb.codec.PixelFormat;
import io.github.externalvnc.repo.manager.rfb.codec.RectangleHeader;
import io.github.externalvnc.repo.manager.rfb.codec.ZlibDecoder;
import io.github.externalvnc.repo.manager.rfb.codec.ZrleDecoder;
import io.github.externalvnc.repo.manager.rfb.quality.EncodingSwitchCoordinator;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.TimeUnit;
import java.util.zip.Deflater;
import org.junit.Test;

/**
 * Deterministic JVM soak stress test and 5-resolution framebuffer/codec benchmark (T12a):
 * <ul>
 *   <li>30 min static desktop + 30 min mixed dynamic traffic + 20 encoding switch/rollback cycles
 *       + 100 reconnect cycles + 20 display scope narrow/restore cycles.</li>
 *   <li>Multi-resolution ZRLE full-frame seed, Zlib dirty-rect decode, and local full-frame
 *       snapshot rebuild across 320x180, 1920x1080, 2560x1440, 3840x2160, and 4740x2160.</li>
 * </ul>
 */
public class LongSessionSoakAndMultiResTest {
    private static final long SEC = TimeUnit.SECONDS.toNanos(1);

    @Test public void soak_longSessionStaticMixedSwitchReconnectAndDisplayChurnRemainsBounded() {
        int threadsBefore = Thread.activeCount();
        long now = 10 * SEC;

        // 1) 30 min static desktop (1,800 ticks @ 1s): zero false stall / recovery triggers
        FramePipelineProgress pipe = new FramePipelineProgress(1L, () -> 0L);
        pipe.recordOutputState(FramePipelineProgress.OutputType.PAD, 1L, true, false, 0L);
        pipe.recordGenerationChanged(1L, now);
        pipe.recordValidatedFramePublished(1L, 1L, true, now);
        pipe.recordFrameEnqueued(1L, 1L, 0, 0L, now);
        pipe.recordFrameApplied(1L, 1L, now);
        pipe.recordFrameDrawn(1L, 1L, now);
        FrameHealthMonitor healthMonitor = new FrameHealthMonitor();
        int nonIdleDuringStatic = 0;
        for (int sec = 1; sec <= 1800; sec++) {
            now += SEC;
            FrameHealthMonitor.Assessment a = healthMonitor.evaluate(now,
                    new FrameHealthMonitor.Observation(pipe.snapshot(now), true, false, false, false,
                            false, 0L, 0L, 0L, 0L));
            if (sec >= 6 && a.state() != FrameHealthState.IDLE) nonIdleDuringStatic++;
            assertFalse("Static desktop must never suggest remote probe at sec=" + sec, a.suggestRemoteProbe());
        }
        assertEquals("30 min static desktop must stay cleanly IDLE without false freeze triggers",
                0, nonIdleDuringStatic);

        // 2) 30 min mixed dynamic traffic (900 ticks @ 2s alternating heavy bursts and calm periods)
        QualitySettings quality = new QualitySettings(QualityMode.AUTO, 0, 0, QualitySettings.Color.RGB565, true);
        TrafficControlPreferences prefs = TrafficControlPreferences.defaults().withSoftBudgetMbPerMin(5.0);
        AdaptiveTrafficController traffic = new AdaptiveTrafficController(quality, 30, prefs);
        int currentFps = 30;
        int overBudgetUpwardOscillations = 0;
        int fpsMin = 30;
        for (int step = 0; step < 900; step++) {
            now += 2 * SEC;
            boolean heavy = (step % 60) < 35; // 70s heavy @ 24 MB/min, 50s calm @ 1 MB/min
            double mbMin = heavy ? 24.0 : 1.0;
            long rxWindow = (long) (mbMin * 1_000_000.0 / 6.0);
            SessionMetrics.Sample sample = new SessionMetrics.Sample(2 * SEC,
                    heavy ? 800_000L : 33_000L, 1_000L, 20, 20, 20, 20, 0, 0,
                    25, 0, 0, 0, 0, 0, 0, 5, 5, 5, 2, 2, 2, 0, 0, 5, 5, 5, 5, 2);
            TrafficEstimate est = new TrafficEstimate(TrafficEstimate.State.ACTIVE, 10_000L, rxWindow, 0L,
                    mbMin * 8.0 / 60.0, 0.0, mbMin, mbMin * 60.0, rxWindow * 10L, 1000L);
            AdaptiveTrafficController.Evaluation eval = traffic.evaluate(
                    sample, null, null, pipe.snapshot(now), est,
                    ApplePushStatus.standardRfb(), false, false,
                    DisplayScopeStatus.initial(), null, null,
                    EncodingMode.COMPATIBLE, currentFps, false, now);
            int nextFps = eval.fpsDecision().fps();
            var action = eval.additionalAction();
            if (action.kind() == io.github.externalvnc.common.TrafficAction.Kind.ADJUST_FPS) {
                nextFps = action.toFps();
                traffic.budgetApplied(action.token(), nextFps, now);
                traffic.recordActionOutcome(action.token(), io.github.externalvnc.common.TrafficAction.Result.EFFECTIVE,
                        "modelled_response", now);
            }
            if (heavy && traffic.softBudgetFpsCap() > 0 && nextFps > currentFps) {
                overBudgetUpwardOscillations++;
            }
            currentFps = nextFps;
            fpsMin = Math.min(fpsMin, currentFps);
            assertTrue("FPS must remain within legal bounds [5, 60]", currentFps >= 5 && currentFps <= 60);
        }
        assertEquals("Zero upward FPS oscillation while over soft budget", 0, overBudgetUpwardOscillations);
        assertTrue("Mixed heavy traffic must engage soft budget step-down", fpsMin < 30);

        // 3) 20 encoding switch / rollback / timeout / enqueue-fail cycles: bounded history & 0 hung state
        EncodingSwitchCoordinator coord = new EncodingSwitchCoordinator();
        EncodingCapabilities caps = new EncodingCapabilities(
                EncodingMode.COMPATIBLE, EncodingMode.COMPATIBLE, true, "RGB565",
                new LinkedHashSet<>(Arrays.asList(0, 1, 6, 16, 1002, 1011)),
                Arrays.asList(6, 1, 0), Collections.emptySet(), Collections.emptySet(), Collections.emptySet(),
                0, EncodingCapabilities.FallbackReason.NONE);
        for (int cycle = 1; cycle <= 20; cycle++) {
            now += SEC;
            List<Integer> nextList = Arrays.asList(16, 6, 1, 0, 2000 + cycle);
            EncodingSwitchCoordinator.Plan plan = coord.requestSwitch(
                    EncodingMode.COMPATIBLE, EncodingMode.ZRLE_PREFERRED,
                    Arrays.asList(6, 1, 0), nextList, true, true, cycle, now);
            assertNotNull(plan);
            int mode = cycle % 4;
            if (mode == 0) {
                // Commit cleanly
                assertNotNull(coord.takeReadyForBoundaryFlush(now));
                assertTrue(coord.beginSending(plan.switchGeneration(), now));
                assertTrue(coord.markFlushed(plan.switchGeneration(), now + SEC));
                caps = caps.withRuntimeSwitchFlushed(EncodingMode.ZRLE_PREFERRED, nextList);
                assertTrue(coord.onDecodedRectangle(EncodingId.ZRLE, true));
                assertTrue(coord.onTargetFramePublished(1L, cycle * 10L, now + SEC));
                assertTrue(coord.onFrameApplied(1L, cycle * 10L));
                assertEquals(EncodingSwitchCoordinator.State.EFFECTIVE, coord.snapshot().state());
                caps = caps.withRuntimeSwitchCommitted(EncodingId.ZRLE);
            } else if (mode == 1) {
                // Enqueue failure
                assertNotNull(coord.takeReadyForBoundaryFlush(now));
                assertNotNull(coord.onEnqueueFailed(plan.switchGeneration(), now + SEC));
            } else if (mode == 2) {
                // Boundary wait timeout
                now += 16 * SEC;
                assertEquals(EncodingSwitchCoordinator.TimeoutOutcome.FAILED_BEFORE_WIRE, coord.checkTimeout(now));
            } else {
                // The prior encoding is useful evidence while the rollback remains unconfirmed.
                assertNotNull(coord.takeReadyForBoundaryFlush(now));
                assertTrue(coord.beginSending(plan.switchGeneration(), now));
                assertTrue(coord.markFlushed(plan.switchGeneration(), now + SEC));
                EncodingSwitchCoordinator.CancelResult cr = coord.cancelDetailed(
                        "PREEMPTED", io.github.externalvnc.common.EncodingSwitchEvent.Reason.CANCELLED_PREEMPT);
                assertTrue(cr.wireWasSent());
                assertNotNull(coord.takeRollbackForBoundaryFlush(now + 2 * SEC));
                assertTrue(coord.beginRollbackSend(plan.switchGeneration(), now + 2 * SEC));
                assertTrue(coord.markRollbackFlushed(plan.switchGeneration(), now + 2 * SEC));
                coord.onDecodedRectangle(EncodingId.ZLIB, true);
                assertTrue(coord.snapshot().rollbackObserved());
                assertEquals(EncodingSwitchCoordinator.TimeoutOutcome.ROLLBACK_TIMED_OUT,
                        coord.checkTimeout(now + 13 * SEC));
                assertEquals(EncodingSwitchCoordinator.State.ROLLBACK_UNCONFIRMED, coord.snapshot().state());
            }
            assertFalse("Cycle " + cycle + " must terminate cleanly with zero hung switch", coord.isInFlight());
            assertTrue("Historical encoding set must stay strictly bounded <= 16",
                    caps.historicallyAdvertised().size() <= EncodingCapabilities.MAX_HISTORICAL_ENCODINGS);
            if (mode == 3) coord = new EncodingSwitchCoordinator();
        }

        // 4) 100 reconnect cycles across 2 logical sessions: bounded epoch ring & zero cross-session leak
        TrafficEstimator estimator = new TrafficEstimator();
        estimator.resetForNewLogicalSession(1L);
        SessionMetrics.Sample empty = new SessionMetrics(System::nanoTime).snapshot(false);
        for (long e = 1L; e <= 100L; e++) {
            estimator.commitTransportTotals(1L, e, 40_000L, 1_500L);
            assertTrue(estimator.trackedEpochCount() <= TrafficEstimator.MAX_TRACKED_EPOCHS);
        }
        TrafficEstimate after100 = estimator.estimate(true, 101L, empty, 0L, 0L);
        assertEquals(4_000_000L, after100.sessionRxBytes());
        assertEquals(150_000L, after100.sessionTxBytes());

        estimator.resetForNewLogicalSession(2L);
        estimator.commitTransportTotals(1L, 101L, 7_777_777L, 555_555L); // stale session #1 callback
        TrafficEstimate freshSession = estimator.estimate(true, 1L, empty, 0L, 0L);
        assertEquals(0L, freshSession.sessionRxBytes());

        // 5) 20 display scope narrow/restore cycles
        DisplayScopeController scope = new DisplayScopeController();
        List<RemoteDisplay> dual = Arrays.asList(
                new RemoteDisplay(1L, 0, 0, 1920, 1080, true),
                new RemoteDisplay(2L, 1920, 0, 2820, 2160, false));
        scope.onRemoteDisplaysChanged(dual, true);
        scope.onServerGeometry(4740, 2160, null);
        for (int i = 0; i < 20; i++) {
            now += SEC;
            scope.recordInteractionCoordinate(300, 300);
            scope.onSwitchRequested(1L, true, now);
            assertTrue(scope.onServerGeometry(1920, 1080, 1L));
            assertEquals(DisplayScopeStatus.ScopeMode.SINGLE_DISPLAY, scope.status().mode());
            scope.onSwitchRequested(null, false, now + SEC);
            scope.onServerGeometry(4740, 2160, null);
            assertEquals(DisplayScopeStatus.ScopeMode.ALL_DISPLAYS, scope.status().mode());
            assertFalse(scope.status().verifying());
        }

        int threadsAfter = Thread.activeCount();
        assertTrue("Soak test must not leak threads (before=" + threadsBefore + ", after=" + threadsAfter + ")",
                threadsAfter <= threadsBefore + 2);
    }

    @Test public void multiResolution_zrleSeedZlibDirtyAndLocalSnapshotAcrossFiveResolutions() throws Exception {
        int[][] resolutions = {
                {320, 180},
                {1920, 1080},
                {2560, 1440},
                {3840, 2160},
                {4740, 2160}
        };
        PixelFormat fmt = PixelFormat.forFastColor(true); // RGB565 (16 bpp)
        for (int[] res : resolutions) {
            int w = res[0], h = res[1];
            FramebufferState fb = new FramebufferState();
            fb.resize(w, h);
            DecodeContext ctx = new DecodeContext(fmt, fb, System::nanoTime, true);

            // Build solid-tile ZRLE full-frame seed (red = RGB565 0xf800 -> ARGB 0xffff0000)
            byte[] zrlePayload = buildSolidZrle565(w, h, 0xf800);
            // Build 10 Zlib 128x128 dirty rectangles (green = RGB565 0x07e0 -> ARGB 0xff00ff00)
            int rw = Math.min(128, w), rh = Math.min(128, h);
            byte[][] zlibPayloads = buildZlibSeries565(rw, rh, 0x07e0, 10);

            try (ZrleDecoder zrle = new ZrleDecoder(); ZlibDecoder zlib = new ZlibDecoder()) {
                long t0 = System.nanoTime();
                DecodeResult seedResult = zrle.decode(
                        new DataInputStream(new ByteArrayInputStream(zrlePayload)),
                        new RectangleHeader(0, 0, w, h, EncodingId.ZRLE), ctx);
                long seedUs = TimeUnit.NANOSECONDS.toMicros(System.nanoTime() - t0);
                assertTrue(seedResult.updatesPixels());
                fb.markValid(0, 0, w, h);
                assertTrue(fb.isComplete());

                long t1 = System.nanoTime();
                for (int i = 0; i < zlibPayloads.length; i++) {
                    int rx = (i * 16) % Math.max(1, w - rw + 1);
                    int ry = (i * 12) % Math.max(1, h - rh + 1);
                    DecodeResult dr = zlib.decode(
                            new DataInputStream(new ByteArrayInputStream(zlibPayloads[i])),
                            new RectangleHeader(rx, ry, rw, rh, EncodingId.ZLIB), ctx);
                    assertTrue(dr.updatesPixels());
                }
                long dirtyTotalUs = TimeUnit.NANOSECONDS.toMicros(System.nanoTime() - t1);

                long t2 = System.nanoTime();
                FramebufferState.FullSnapshot snap;
                fb.lock();
                try {
                    snap = fb.snapshotFullLocked();
                } finally {
                    fb.unlock();
                }
                long snapUs = TimeUnit.NANOSECONDS.toMicros(System.nanoTime() - t2);

                assertNotNull(snap);
                assertEquals(w, snap.width());
                assertEquals(h, snap.height());
                assertEquals(0xff00ff00, snap.pixels()[0]); // (0,0) updated by first dirty rect
                assertEquals(0xffff0000, snap.pixels()[w * h - 1]); // bottom-right untouched red seed

                double fbMiB = ((long) w * h * 4L) / (1024.0 * 1024.0);
                System.out.printf(Locale.US,
                        "[MULTI_RES_BENCH] %dx%d zrleSeedBytes=%d zrleSeedMs=%.2f zlib10DirtyAvgMs=%.2f snapshotMs=%.2f fbMiB=%.2f%n",
                        w, h, zrlePayload.length, seedUs / 1000.0, (dirtyTotalUs / 10.0) / 1000.0,
                        snapUs / 1000.0, fbMiB);
            }
        }
    }

    private static byte[] buildSolidZrle565(int w, int h, int rgb565) throws Exception {
        int tilesX = (w + 63) / 64;
        int tilesY = (h + 63) / 64;
        ByteArrayOutputStream raw = new ByteArrayOutputStream(tilesX * tilesY * 3);
        int lo = rgb565 & 0xff;
        int hi = (rgb565 >>> 8) & 0xff;
        for (int i = 0; i < tilesX * tilesY; i++) {
            raw.write(1); // subencoding 1 = solid tile
            raw.write(lo);
            raw.write(hi);
        }
        Deflater def = new Deflater(Deflater.BEST_SPEED);
        try {
            byte[] compressed = deflateSyncFlush(def, raw.toByteArray());
            ByteArrayOutputStream framed = new ByteArrayOutputStream(4 + compressed.length);
            DataOutputStream out = new DataOutputStream(framed);
            out.writeInt(compressed.length);
            out.write(compressed);
            return framed.toByteArray();
        } finally {
            def.end();
        }
    }

    private static byte[][] buildZlibSeries565(int w, int h, int rgb565, int count) throws Exception {
        byte[] raw = new byte[w * h * 2];
        byte lo = (byte) (rgb565 & 0xff);
        byte hi = (byte) ((rgb565 >>> 8) & 0xff);
        for (int i = 0; i < raw.length; i += 2) {
            raw[i] = lo;
            raw[i + 1] = hi;
        }
        Deflater def = new Deflater(Deflater.BEST_SPEED);
        try {
            byte[][] result = new byte[count][];
            for (int i = 0; i < count; i++) {
                byte[] compressed = deflateSyncFlush(def, raw);
                ByteArrayOutputStream framed = new ByteArrayOutputStream(4 + compressed.length);
                DataOutputStream out = new DataOutputStream(framed);
                out.writeInt(compressed.length);
                out.write(compressed);
                result[i] = framed.toByteArray();
            }
            return result;
        } finally {
            def.end();
        }
    }

    private static byte[] deflateSyncFlush(Deflater def, byte[] input) {
        def.setInput(input);
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buf = new byte[8192];
        while (true) {
            int n = def.deflate(buf, 0, buf.length, Deflater.SYNC_FLUSH);
            if (n > 0) out.write(buf, 0, n);
            if (n < buf.length && def.needsInput()) break;
        }
        return out.toByteArray();
    }
}
