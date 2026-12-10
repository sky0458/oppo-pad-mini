package io.github.externalvnc.common;

import static org.junit.Assert.assertEquals;

import io.github.externalvnc.common.PixelCopyStats.Cause;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.Test;

public class PixelCopyStatsTest {
    @Test public void completedWindowPairsOnlyDamageCopiesAndReportsBaselineSeparately() {
        AtomicLong now = new AtomicLong();
        SessionMetrics metrics = new SessionMetrics(now::get);
        var timings = metrics.timings();
        timings.capturePixels(Cause.INITIAL_BASELINE, 100, 400, 400, 10);
        timings.capturePixels(Cause.BANDS, 30, 80, 80, 20);
        timings.capturePixels(Cause.DAMAGE_BOUNDING_EXPANSION, 20, 390, 400, 30);
        timings.capturePixels(Cause.OUTPUT_REBIND, 0, 400, 400, 40);
        timings.capturePixels(Cause.EXACT_PATCHES, 0, 10, 10, 50);
        timings.captureBuffer(400, true, false);
        timings.captureBuffer(400, true, true);
        timings.captureBuffer(80, false, false);
        timings.captureBuffer(80, false, true);
        for (int i = 0; i < 3; i++) {
            timings.recordLock(2_000_000, 10_000_000, true);
            timings.recordLock(5_000_000, 20_000_000, false);
            timings.captureLockMissed(40_000_000);
        }
        metrics.decodedRectangle(1011, 50, 10, 0, 1, 2, 400, 10);
        now.set(SessionMetrics.WINDOW_NS);

        var completed = metrics.controlWindowAfter(0).stages();
        var sample = completed.pixels();
        assertEquals(List.of(new PixelCopyStats.Copy(Cause.INITIAL_BASELINE, 1, 1600, 10),
                new PixelCopyStats.Copy(Cause.OUTPUT_REBIND, 1, 1600, 40),
                new PixelCopyStats.Copy(Cause.DAMAGE_BOUNDING_EXPANSION, 1, 1600, 30),
                new PixelCopyStats.Copy(Cause.EXACT_PATCHES, 1, 40, 50),
                new PixelCopyStats.Copy(Cause.BANDS, 1, 320, 20)), sample.copies());
        assertEquals(50, sample.writtenPixels());
        assertEquals(1280, sample.plannedPixels());
        assertEquals(1290, sample.copiedPixels());
        assertEquals(9.6, sample.amplification(), .001);
        assertEquals(400, sample.decodedTiles());
        assertEquals(10, sample.writtenTiles());
        assertEquals(3, sample.lockMisses());
        assertEquals(2, sample.arrayAllocations());
        assertEquals(1920, sample.allocatedBytes());
        assertEquals(1, sample.fullAllocations());
        assertEquals(1, sample.fullReuses());
        assertEquals(2, completed.readerWaitP95Ms());
        assertEquals(10, completed.readerHeldP95Ms());
        assertEquals(40, completed.captureWaitP95Ms());
        assertEquals(20, completed.captureHeldP95Ms());
        assertEquals(3, completed.fullCopies());
        assertEquals(2, completed.baselineCopies());

        now.set(11 * SessionMetrics.WINDOW_NS);
        timings.capturePixels(Cause.RECOVERY_SNAPSHOT, 0, 400, 400, 10);
        assertEquals(-1, timings.snapshot(false).pixels().amplification(), .001);
    }
}
