package io.github.externalvnc.common;

import java.util.concurrent.atomic.AtomicLong;
import org.junit.Test;
import static org.junit.Assert.*;

public class SessionMetricsTest {
    @Test public void renderSettingsIncludeTheEffectivePresentationCap() {
        var timings = new SessionMetrics(() -> 1).timings();
        timings.renderProfile(RenderProfile.SMOOTH);
        timings.presentationTarget(60);
        assertEquals(" renderProfile=SMOOTH presentationLimitFps=60", timings.renderSettings());
    }

    @Test public void controlWindowKeepsTimingsAndCountersOnTheSameBoundary() {
        AtomicLong clock = new AtomicLong(100);
        SessionMetrics metrics = new SessionMetrics(clock::get);
        assertNull(metrics.controlWindowAfter(0));
        metrics.read(600);
        metrics.decodedRectangle(0, 100, 600, 600, 2_000_000, 5_000_000);
        clock.addAndGet(SessionMetrics.WINDOW_NS);
        metrics.read(900);
        metrics.decodedRectangle(0, 200, 900, 900, 4_000_000, 10_000_000);
        var first = metrics.controlWindowAfter(0);
        assertEquals(1L, first.number());
        assertEquals(100L, first.startedAtNs());
        assertEquals(600, first.rates().rxBytes());
        assertEquals(100, first.stages().decodedPixels());
        assertNull(metrics.controlWindowAfter(first.number()));
        clock.addAndGet(SessionMetrics.WINDOW_NS);
        var next = metrics.controlWindowAfter(first.number());
        assertEquals(900, next.rates().rxBytes());
        assertEquals(200, next.stages().decodedPixels());
    }

    @Test public void presentationOverrunHistoryPreservesSubToleranceDelaysAndSkippedSlots() {
        AtomicLong clock = new AtomicLong(100);
        var metrics = new SessionMetrics(clock::get);
        var frames = metrics.timings();
        frames.presentationAttempt(true, 0, 1, 100, 1, 0);
        frames.presentationAttempt(true, 0, 1, 100, 2_000_000, 0);
        frames.presentationAttempt(true, 0, 1, 100, 41_000_000, 1);
        frames.presentationAttempt(true, 0, 1, 100, -1, 0);
        var measured = frames.snapshot(false).presentation();
        assertEquals(1, measured.deadlineMisses());
        assertEquals(1, measured.skippedSlots());
        assertEquals(2, measured.overrunP50Ms());
        assertEquals(50, measured.overrunP95Ms());
    }

    @Test public void transportLivenessDistinguishesInboundProgressFromWritesAndStaticPixels() {
        var idle = new TransportProgress(24000, 24000, 24000, -1, -1, -1, 5);
        assertEquals(TransportProgress.Liveness.IDLE_UNCONFIRMED, idle.liveness(ConnectionHealth.IDLE));
        assertEquals(TransportProgress.Liveness.PROBE_SENT, idle.liveness(ConnectionHealth.PROBING));
        assertEquals(TransportProgress.Liveness.STALLED, idle.liveness(ConnectionHealth.STALLED));
        var bytes = new TransportProgress(20, 6000, 15000, 6000, 10, -1, 15000);
        assertEquals(TransportProgress.Liveness.READ_PROGRESS, bytes.liveness(ConnectionHealth.SLOW));
        var control = new TransportProgress(400, 300, 42000, -1, -1, -1, -1);
        assertEquals(TransportProgress.Liveness.RECENT_PROTOCOL, control.liveness(ConnectionHealth.HEALTHY));
    }

    @Test public void separatesWireBytesPixelUpdatesApplicationAndDistinctDraws() {
        AtomicLong clock = new AtomicLong();
        SessionMetrics metrics = new SessionMetrics(clock::get);
        metrics.read(600);
        metrics.written(30);
        metrics.requested(false);
        metrics.received(4_000_000, -1, 150);
        metrics.applied(1_000_000);
        metrics.drawn(1, 2);
        metrics.drawn(1, 2); // Repaint or cursor invalidation.
        metrics.drawn(1, 1); // Superseded frame.
        clock.set(SessionMetrics.WINDOW_NS);
        SessionMetrics.Sample sample = metrics.snapshot(true);
        assertEquals(600, sample.rxBytes());
        assertEquals(30, sample.txBytes());
        assertEquals(.5f, sample.receiveFps(), 0f);
        assertEquals(.5f, sample.applyFps(), 0f);
        assertEquals(.5f, sample.drawFps(), 0f);
        assertEquals(100, sample.dirtyPercent());
        assertEquals(-1, sample.firstByteP90Ms());
        assertEquals(-1, sample.decodeP90Ms());
        clock.set(25_000_000_000L);
        assertEquals(0, metrics.snapshot(false).rxBytes());
    }

    @Test public void completedWindowRetainsQueuePressureAfterTheMainThreadCatchesUp() {
        AtomicLong clock = new AtomicLong();
        SessionMetrics metrics = new SessionMetrics(clock::get);
        metrics.renderQueue(3, clock.get());
        clock.set(800_000_000);
        metrics.renderQueue(0, 0);
        clock.set(SessionMetrics.WINDOW_NS);
        SessionMetrics.Sample sample = metrics.snapshot(true);
        assertEquals(0, sample.renderDepth());
        assertEquals(3, sample.renderPeak());
        assertEquals(800, sample.peakRenderAgeMs());
    }

    @Test public void encodingStatisticsSeparateCodecsComputeComparableRatiosAndTrackPeakRfbRates() {
        // UT-32
        AtomicLong clock = new AtomicLong();
        SessionMetrics metrics = new SessionMetrics(clock::get);
        metrics.setEncodingFallbackCount(1);

        // Window 0 (0..2s): high traffic burst (250_000 bytes in 2s = 1.0 Mbps RFB app-layer rate)
        metrics.read(250_000);
        metrics.written(1_000);
        // ZRLE: 1000 px (RGB565 -> 2000 raw ref bytes), 400 payload bytes -> 5:1 ratio, 80% savings
        metrics.decodedRectangle(EncodingCapabilities.ENCODING_ZRLE, 1000, 400, 2000, 1_000_000L, 4_000_000L);
        // Zlib: 500 px (RGB565 -> 1000 raw ref bytes), 1200 payload bytes -> ratio < 1.0 (0.833:1) allowed
        metrics.decodedRectangle(EncodingCapabilities.ENCODING_ZLIB, 500, 1200, 1000, 500_000L, 2_000_000L);
        // CopyRect: 2000 px, 4 payload bytes, 0 raw ref -> excluded from comparable compression ratio!
        metrics.decodedRectangle(EncodingCapabilities.ENCODING_COPY_RECT, 2000, 4, 0, 100_000L, 1_000_000L);
        // ARD Thousands: 400 px (2B/px -> 800 raw ref), 200 payload bytes -> 4:1
        metrics.decodedRectangle(EncodingCapabilities.ENCODING_ARD_THOUSANDS, 400, 200, 800, 300_000L, 8_000_000L);
        metrics.decodeError(EncodingCapabilities.ENCODING_ARD_THOUSANDS);

        // Advance to window 1 (2..4s): lower traffic burst (50_000 bytes in 2s = 0.2 Mbps)
        clock.set(SessionMetrics.WINDOW_NS);
        metrics.read(50_000);
        clock.set(2 * SessionMetrics.WINDOW_NS);

        EncodingStatistics stats = metrics.encodingSnapshot(false);
        assertTrue(stats.hasData());
        assertTrue(stats.observedArdThousands());
        assertEquals(1, stats.fallbackCount());
        assertEquals(300_000L, stats.totalRfbRxBytes());
        assertEquals(1_000L, stats.totalRfbTxBytes());
        assertEquals(1.0f, stats.peakRxMbps(), 0.001f);
        assertEquals(0.6f, stats.averageRxMbps(), 0.001f);

        // Comparable totals exclude CopyRect: rawRef = 2000 + 1000 + 800 = 3800, payload = 400 + 1200 + 200 = 1800
        assertEquals(3800.0 / 1800.0, stats.overallCompressionRatio(), 0.0001);
        assertEquals(1.0 - 1800.0 / 3800.0, stats.overallSavingsRatio(), 0.0001);
        assertTrue(stats.overallDecodeP50Ms() >= 1);
        assertTrue(stats.overallDecodeP95Ms() >= stats.overallDecodeP50Ms());

        // Entries sorted by descending payloadBytes: Zlib (1200), ZRLE (400), ARD Thousands (200), CopyRect (4)
        assertEquals(4, stats.entries().size());
        assertEquals(EncodingCapabilities.ENCODING_ZLIB, stats.entries().get(0).encodingId());
        assertTrue(stats.entries().get(0).compressionRatio() < 1.0);
        assertEquals(EncodingCapabilities.ENCODING_ZRLE, stats.entries().get(1).encodingId());
        assertEquals(5.0, stats.entries().get(1).compressionRatio(), 0.0001);
        assertEquals(0.8, stats.entries().get(1).savingsRatio(), 0.0001);
        assertEquals(EncodingCapabilities.ENCODING_ARD_THOUSANDS, stats.entries().get(2).encodingId());
        assertEquals(1L, stats.entries().get(2).decodeErrors());
        assertEquals(EncodingCapabilities.ENCODING_COPY_RECT, stats.entries().get(3).encodingId());
        assertFalse(stats.entries().get(3).comparableCompression());
        assertTrue(Double.isNaN(stats.entries().get(3).compressionRatio()));

        // Shares sum to 1.0 across all observed encodings.
        double byteShareSum = stats.entries().stream().mapToDouble(EncodingStatistics.Entry::byteShare).sum();
        double pixelShareSum = stats.entries().stream().mapToDouble(EncodingStatistics.Entry::pixelShare).sum();
        double decodeShareSum = stats.entries().stream().mapToDouble(EncodingStatistics.Entry::decodeTimeShare).sum();
        assertEquals(1.0, byteShareSum, 0.0001);
        assertEquals(1.0, pixelShareSum, 0.0001);
        assertEquals(1.0, decodeShareSum, 0.0001);

        // Window expires cleanly after 25s without losing cumulative RFB totals.
        clock.set(25_000_000_000L);
        EncodingStatistics expired = metrics.encodingSnapshot(false);
        assertFalse(expired.hasData());
        assertEquals(EncodingStatistics.NONE, expired.activeEncodingId());
        assertNull(expired.activeEncodingName());
        assertEquals(300_000L, expired.totalRfbRxBytes());
    }

    @Test public void mvsMetricsTrackedSeparatelyAndExcludedFromLosslessRatio() {
        AtomicLong clock = new AtomicLong();
        SessionMetrics metrics = new SessionMetrics(clock::get);

        // Record MVS rectangles (lossy stateful: rawReferenceBytes=0) alongside Zlib (lossless)
        metrics.decodedRectangle(EncodingCapabilities.ENCODING_ARD_MVS, 0, 133, 0, 100_000L, 1_000_000L);
        metrics.decodedRectangle(EncodingCapabilities.ENCODING_ARD_MVS, 64_000, 3_200, 0, 500_000L, 6_000_000L);
        metrics.decodedRectangle(EncodingCapabilities.ENCODING_ZLIB, 1_000, 500, 2_000, 200_000L, 2_000_000L);
        metrics.updateMvsStats(new MvsStats(
                "READY", 3_333L, 1L, 1L, 3L, 400L, 120L, 40L,
                80L, 60L, 20L, 0L, 0L, 40, 1, 2, 12_000_000L, -1L, -1L));

        EncodingStatistics stats = metrics.encodingSnapshot(false);
        assertTrue(stats.observedArdMvs());
        assertFalse(stats.observedArdThousands());
        // Overall lossless ratio must reflect ONLY Zlib (2000/500 = 4:1), excluding MVS!
        assertEquals(4.0, stats.overallCompressionRatio(), 0.0001);

        EncodingStatistics.Entry mvsEntry = stats.entries().stream()
                .filter(e -> e.encodingId() == EncodingCapabilities.ENCODING_ARD_MVS)
                .findFirst().orElseThrow();
        assertEquals("ARD MVS", mvsEntry.name());
        assertEquals(2L, mvsEntry.rectangleCount());
        assertEquals(3_333L, mvsEntry.payloadBytes());
        assertFalse(mvsEntry.comparableCompression());
        assertTrue(Double.isNaN(mvsEntry.compressionRatio()));

        MvsStats mvs = stats.mvs();
        assertNotNull(mvs);
        assertTrue(mvs.hasActivity());
        assertEquals(0.75, mvs.renderCacheHitRate(), 0.0001);
        assertTrue(mvs.decodeP50Ms() >= 1);
        assertTrue(mvs.decodeP95Ms() >= mvs.decodeP50Ms());
    }
}
