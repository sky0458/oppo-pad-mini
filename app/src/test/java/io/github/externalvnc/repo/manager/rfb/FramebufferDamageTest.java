package io.github.externalvnc.repo.manager.rfb;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotSame;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;

import io.github.externalvnc.common.FrameCapture;
import io.github.externalvnc.common.FrameMetadata;
import io.github.externalvnc.common.PixelCopyStats.Cause;
import io.github.externalvnc.common.SessionMetrics;
import io.github.externalvnc.repo.manager.rfb.codec.DecodeResult;
import io.github.externalvnc.repo.manager.rfb.codec.EncodingId;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.Test;

public class FramebufferDamageTest {
    private final FramebufferState pixels = new FramebufferState();
    private final FramebufferDamage damage = new FramebufferDamage();
    private final SessionMetrics metrics = new SessionMetrics(System::nanoTime);
    private final AtomicInteger wakes = new AtomicInteger();

    @Test public void overlappingAndSeparatedEditsRoundTripOnlyTheirLatestPixels() throws Exception {
        resize(112, 95);
        edit(0, 0, 20, 40, 41, 10);
        edit(16, 10, 16, 40, 42, 11);
        edit(111, 94, 1, 1, 82, 12);
        assertEquals(10, damage.pendingSince());
        FrameCapture rendered = capture(false, false);
        assertNull(rendered.pixels());
        assertEquals(41, capturedPixel(rendered, 2, 2));
        assertEquals(42, capturedPixel(rendered, 20, 15));
        assertEquals(82, capturedPixel(rendered, 111, 94));
        assertEquals(1321, metrics.timings().snapshot(false).pixels().writtenPixels());
        assertEquals(0, damage.pendingPixels());
        assertNull(capture(false, false));
        rendered.finish(true);
        assertNull(capture(false, false));
        assertEquals(0, wakes.get());

        edit(0, 0, 32, 50, 102, 20);
        var next = capture(false, false);
        assertEquals(102, next.regions().get(0).argb[3]);
        next.finish(true);
    }

    @Test public void rejectingAStaleBatchRetainsBothOldAndNewDamage() throws Exception {
        resize(128, 96);
        edit(0, 0, 1, 1, 17, 10);
        var first = capture(false, false);
        edit(65, 65, 1, 1, 29, 20);
        first.finish(false);
        first.finish(false); // A late duplicate release cannot consume another lease.
        assertEquals(1, wakes.get());
        assertEquals(10, damage.pendingSince());
        var next = capture(false, false);
        assertEquals(2, next.regions().size());
        assertEquals(17, next.regions().get(0).argb[0]);
        assertEquals(29, capturedPixel(next, 65, 65));
        next.finish(true);

        edit(33, 33, 1, 1, 37, 25);
        capture(false, false).finish(false);
        assertEquals(25, damage.pendingSince());
        var after = capture(false, false);
        after.finish(true);
    }

    @Test public void localSnapshotLeavesDecoderDamagePendingAndDenseUpdatesUseOneFullCopy() throws Exception {
        resize(128, 96);
        edit(16, 16, 1, 1, 23, 10);
        var full = capture(true, true);
        assertNotSame(pixels.pixels(), full.pixels());
        assertEquals(23, full.pixels()[16 + 16 * 128]);
        assertTrue(damage.pendingPixels() > 0);
        full.finish(true);
        capture(false, false).finish(true);

        edit(0, 0, 128, 96, 25, 20);
        var dense = capture(false, false);
        assertEquals(25, dense.pixels()[0]);
        dense.finish(true);
        assertEquals(2, metrics.timings().snapshot(false).fullCopies());
        assertEquals(1, metrics.timings().snapshot(false).baselineCopies());
    }

    @Test public void bandsBoundFragmentationAndKeepEdgesValid() throws Exception {
        resize(10_240, 70);
        for (int x = 0; x < 10_240; x += 64) edit(x, 65, 1, 1, 9, 10);
        DecodeResult sparse = DecodeResult.partialPixelUpdate(EncodingId.ARD_MVS, 0, 0, 10240, 70,
                1, 0, 0, 0, 2, List.of(new DecodeResult.DirtyRect(0, 0, 1, 1),
                        new DecodeResult.DirtyRect(99, 0, 1, 1)), 4, 2);
        damage.mark(sparse, 11);
        var compacted = capture(false, false);
        assertTrue(compacted.regions().size() <= 128);
        for (int x = 0; x < 10_240; x += 64) assertEquals(9, capturedPixel(compacted, x, 65));
        compacted.finish(true);
        assertNull(capture(false, false));
    }

    @Test public void oldGenerationAndClosedLeasesCannotReturnStaleArrays() throws Exception {
        damage.mark(new DecodeResult(EncodingId.RAW, 0, 0, 1, 1, 2, 0, 0, 2), 1);
        resize(128, 96);
        damage.mark(DecodeResult.stateUpdate(EncodingId.ARD_MVS, 1, 0, 0), 2);
        edit(0, 0, 1, 1, 17, 10);
        var old = capture(false, false);
        resize(128, 96);
        edit(64, 64, 1, 1, 29, 20);
        assertNull(capture(false, false));
        old.finish(false);
        assertEquals(1, wakes.get());
        var current = capture(false, false);
        assertNotSame(old.regions().get(0).argb, current.regions().get(0).argb);
        assertEquals(29, current.regions().get(0).argb[0]);
        damage.close(metrics.timings());
        current.finish(false);
        damage.mark(new DecodeResult(EncodingId.RAW, 0, 0, 1, 1, 2, 0, 0, 2), 25);
        assertNull(capture(true, false));
        assertEquals(1, wakes.get());
        assertEquals(0, damage.pendingSince());
    }

    @Test public void fragmentedBatchSharesAReusableArrayAndRejectsDifferentGeneration() throws Exception {
        resize(8192, 64);
        for (int x = 0; x < 8192; x += 128) edit(x, 0, 1, 1, 99, 10);
        var first = capture(false, false);
        assertEquals(64, first.regions().size());
        for (var region : first.regions()) assertSame(first.regions().get(0).argb, region.argb);
        first.finish(true);
        for (int x = 0; x < 8192; x += 128) edit(x, 0, 1, 1, 77, 20);
        var second = capture(false, false);
        assertSame(first.regions().get(31).argb, second.regions().get(31).argb);
        for (int x = 0; x < 8192; x += 128) assertEquals(77, capturedPixel(second, x, 0));
        assertEquals(1, metrics.timings().snapshot(false).pixels().arrayAllocations());
        second.finish(true);
        pixels.resize(640, 480); // owner advances before this generation binds to the accumulator.
        assertNull(capture(true, false));
    }

    @Test public void fullArrayReturnsOnceAndAnInflightTrimPreventsRetention() throws Exception {
        resize(128, 96);
        edit(0, 0, 128, 96, 10, 10);
        var first = capture(true, false);
        assertNull(capture(true, false));
        first.finish(true);
        edit(0, 0, 128, 96, 20, 20);
        var second = capture(false, false);
        assertSame(first.pixels(), second.pixels());
        first.finish(false);
        assertNull(capture(true, false));
        damage.trimBuffers();
        second.finish(false);
        var third = capture(false, false);
        assertNotSame(second.pixels(), third.pixels());
        assertEquals(20, third.pixels()[0]);
        third.finish(true);
        var stats = metrics.timings().snapshot(false).pixels();
        assertEquals(2, stats.fullAllocations());
        assertEquals(1, stats.fullReuses());
        assertEquals(128 * 96 * Integer.BYTES, stats.peakLeasedBytes());
        assertEquals(stats.peakLeasedBytes(), stats.peakIdleBytes());
    }

    @Test public void resizeRejectsFullLeaseEvenWhenNewDimensionsHaveIdenticalLength() throws Exception {
        resize(64, 48);
        var first = capture(true, false);
        resize(48, 64);
        assertNull(capture(true, false));
        first.finish(true);
        var second = capture(true, false);
        assertNotSame(first.pixels(), second.pixels());
        second.finish(true);
        damage.trimBuffers();
        var third = capture(true, false);
        assertNotSame(second.pixels(), third.pixels());
        third.finish(true);
    }

    @Test public void concurrentWritesMayGrowTheDamageAndRemainInsideThePreparedCopyPlan() throws Exception {
        resize(128, 96);
        edit(1, 1, 1, 1, 41, 10);
        edit(5, 4, 1, 1, 55, 12);
        var lease = damage.reserve(pixels.generation(), false, false);
        var plan = damage.plan(lease, null, metrics.timings());
        assertEquals(1, plan.rectangles().size());
        assertTrue(damage.prepare(lease, plan, metrics.timings()));
        edit(2, 2, 1, 1, 42, 20);
        assertEquals(FramebufferDamage.Merge.COVERED, damage.mergeCommitted(lease, plan));
        var frame = FrameMetadata.trusted(1, pixels.generation(), 8, 31, 31, true, false, true, 0);
        var batch = damage.copy(pixels, frame, lease, plan, metrics.timings(), wakes::incrementAndGet);
        assertEquals(42, capturedPixel(batch, 2, 2));
        batch.finish(true);
    }

    @Test public void fullCopyPlanAbsorbsConcurrentWritesAnywhereInTheGeneration() throws Exception {
        resize(128, 96);
        edit(1, 1, 1, 1, 42, 10);
        var lease = damage.reserve(pixels.generation(), true, false);
        var plan = damage.plan(lease, Cause.CONCURRENT_DAMAGE_FALLBACK, metrics.timings());
        assertTrue(damage.prepare(lease, plan, metrics.timings()));
        edit(125, 94, 3, 2, 73, 20);
        assertEquals(FramebufferDamage.Merge.COVERED, damage.mergeCommitted(lease, plan));
        var frame = FrameMetadata.trusted(1, pixels.generation(), 8, 31, 31, true, false, true, 0);
        var batch = damage.copy(pixels, frame, lease, plan, metrics.timings(), wakes::incrementAndGet);
        assertEquals(73, batch.pixels()[95 * 128 + 127]);
        batch.finish(true);
    }

    @Test public void coverageRequiresAllRowsAndAllPixelsAcrossAdjacentPatches() {
        var writes = new DamageTiles(64, 64);
        writes.mark(2, 4, 20, 30);
        var left = new DamageTiles.Rect(2, 4, 7, 30);
        var upperRight = new DamageTiles.Rect(9, 4, 13, 10);
        var lowerRight = new DamageTiles.Rect(9, 14, 13, 20);
        assertTrue(writes.coveredBy(java.util.List.of(left, upperRight, lowerRight)));
        assertFalse(writes.coveredBy(java.util.List.of(left, upperRight)));
        assertFalse(writes.coveredBy(java.util.List.of(new DamageTiles.Rect(0, 0, 21, 64))));
        writes.mark(39, 60, 1, 1);
        assertFalse(writes.coveredBy(java.util.List.of(left, upperRight, lowerRight)));
    }

    @Test public void growthBoundsRespectRowsAndScanBudget() {
        var writes = new DamageTiles(64, 64);
        assertNull(writes.bounds(128));
        writes.mark(8, 2, 3, 5);
        writes.mark(3, 12, 27, 2);
        assertNull(writes.bounds(1));
        assertEquals(new DamageTiles.Rect(3, 2, 27, 12), writes.bounds(2));
    }

    @Test public void extensionsAreDisjointAndRespectPreparedCapacityAndCost() {
        var first = new DamageTiles.Rect(10, 10, 4, 4);
        var plan = new PatchPlanner.Plan(Cause.EXACT_PATCHES, 16, List.of(first));
        assertNull(PatchPlanner.extend(plan, null, 64));
        var growth = new DamageTiles.Rect(12, 12, 4, 4);
        var result = PatchPlanner.extend(plan, growth, 64);
        assertEquals(List.of(new DamageTiles.Rect(10, 10, 6, 6)), result.rectangles());
        assertEquals(36, result.pixels());
        assertNull(PatchPlanner.extend(plan, growth, 20));
        assertNull(PatchPlanner.extend(plan, new DamageTiles.Rect(0, 0, 30, 30), 1024));
        var full = new PatchPlanner.Plan(Cause.CONCURRENT_DAMAGE_FALLBACK, 4096, List.of());
        assertNull(PatchPlanner.extend(full, growth, 4096));
        var bridge = new PatchPlanner.Plan(Cause.EXACT_PATCHES, 12, List.of(
                new DamageTiles.Rect(0, 0, 2, 2), new DamageTiles.Rect(2, 0, 2, 4)));
        assertNull(PatchPlanner.extend(bridge, new DamageTiles.Rect(0, 2, 3, 2), 64));
        var many = new java.util.ArrayList<DamageTiles.Rect>();
        for (int i = 0; i < 128; i++) many.add(new DamageTiles.Rect(i * 2, 0, 1, 1));
        assertNull(PatchPlanner.extend(new PatchPlanner.Plan(Cause.EXACT_PATCHES, 128, many),
                new DamageTiles.Rect(0, 2, 1, 1), 256));
    }

    @Test public void committedWritesThatArriveDuringPlanningJoinTheSameFrame() throws Exception {
        resize(128, 96);
        edit(1, 0, 1, 1, 41, 10);
        var lease = damage.reserve(pixels.generation(), false, false);
        var plan = damage.plan(lease, null, metrics.timings());
        assertTrue(damage.prepare(lease, plan, metrics.timings()));
        assertEquals(FramebufferDamage.Merge.COVERED, damage.mergeCommitted(lease, plan));
        edit(1, 0, 1, 1, 42, 20);
        assertEquals(FramebufferDamage.Merge.COVERED, damage.mergeCommitted(lease, plan));
        assertTrue(damage.prepare(lease, plan, metrics.timings()));
        edit(65, 65, 1, 1, 81, 30);
        assertEquals(FramebufferDamage.Merge.GREW, damage.mergeCommitted(lease, plan));
        var both = damage.plan(lease, null, metrics.timings());
        assertTrue(damage.prepare(lease, both, metrics.timings()));
        var frame = FrameMetadata.trusted(1, pixels.generation(), 8, 31, 31, true, false, true, 0);
        var batch = damage.copy(pixels, frame, lease, both, metrics.timings(), wakes::incrementAndGet);
        assertEquals(42, capturedPixel(batch, 1, 0));
        assertEquals(81, capturedPixel(batch, 65, 65));
        batch.finish(false);
        assertEquals(10, damage.pendingSince());
        capture(false, false).finish(true);
    }

    @Test public void retiredOrClosedReservationCannotMaterializeAnArray() throws Exception {
        resize(128, 96);
        edit(1, 0, 1, 1, 41, 10);
        var lease = damage.reserve(pixels.generation(), false, false);
        var plan = damage.plan(lease, null, metrics.timings());
        resize(96, 128);
        assertFalse(damage.prepare(lease, plan, metrics.timings()));
        damage.release(lease, false, metrics.timings(), null);
        var active = damage.reserve(pixels.generation(), true, false);
        damage.close(metrics.timings());
        assertFalse(damage.prepare(active, plan, metrics.timings()));
        damage.release(active, false, metrics.timings(), null);
    }

    @Test public void switchingPlansDetachesThePreviousPreparedTicket() throws Exception {
        resize(128, 96);
        edit(1, 0, 1, 1, 41, 10);
        var lease = damage.reserve(pixels.generation(), false, false);
        assertTrue(damage.prepare(lease, damage.plan(lease, null, metrics.timings()), metrics.timings()));
        var previous = lease.ticket;
        assertTrue(damage.prepare(lease, damage.plan(lease, Cause.CONCURRENT_DAMAGE_FALLBACK, metrics.timings()),
                metrics.timings()));
        assertNull(previous.array);
        assertNull(lease.regions);
        damage.release(lease, false, metrics.timings(), null);
    }

    @Test public void allocationReturnsAfterReaderRetiresOldCanonicalStorage() throws Exception {
        var low = new FramebufferDamage(1024 * 1024);
        low.reserveGeometry(180_000, metrics.timings());
        low.reset(1, new FramebufferDamage.Layout(300, 150));
        low.reserveGeometry(290_000, metrics.timings());
        low.reset(2, new FramebufferDamage.Layout(290, 250));
        var lease = low.reserve(2, true, false);
        var plan = low.plan(lease, Cause.INITIAL_BASELINE, metrics.timings());
        assertFalse(low.prepare(lease, plan, metrics.timings()));
        low.release(lease, false, metrics.timings(), null);
        low.readerFinished(metrics.timings());
        var second = low.reserve(2, true, false);
        assertTrue(low.prepare(second, plan, metrics.timings()));
        low.release(second, true, metrics.timings(), null);
        var stats = metrics.timings().snapshot(false).pixels();
        assertEquals(290_000, stats.resources().canonicalBytes());
        assertEquals(0, stats.resources().reservedBytes());
        assertEquals(0, stats.resources().retiredBytes());
    }

    @Test public void mergesAdjacentTileEdgesWithoutFillingGaps() throws Exception {
        resize(128, 128);
        edit(23, 3, 20, 7, 13, 10);
        edit(23, 67, 20, 7, 17, 20);
        assertEquals(280, damage.pendingPixels());
        var frame = capture(false, false);
        assertEquals(2, frame.regions().size());
        assertEquals(23, frame.regions().get(0).x);
        assertEquals(20, frame.regions().get(0).width);
        assertEquals(7, frame.regions().get(0).height);
        assertEquals(67, frame.regions().get(1).y);
        assertEquals(140, frame.regions().get(1).pixelCount());
        frame.finish(true);
    }

    @Test public void scatteredEditsAtOppositeEdgesKeepDisjointNarrowBands() throws Exception {
        resize(1024, 4224);
        for (int y = 0; y < 4224; y += 32) {
            edit(0, y, 1, 1, 11, 10);
            edit(1023, y, 1, 1, 17, 10);
        }
        assertEquals(264, damage.pendingPixels());
        var frame = capture(false, false);
        assertNull(frame.pixels());
        assertEquals(2, frame.regions().size());
        assertEquals(1, frame.regions().get(0).width);
        assertEquals(17, capturedPixel(frame, 1023, 4192));
        assertEquals(0, metrics.timings().snapshot(false).fullCopies());
        frame.finish(true);

        capture(true, false).finish(false);
        assertEquals(0, damage.pendingPixels());
        damage.close(metrics.timings());
        resize(32, 32);
        assertNull(capture(true, false));
    }

    private static int capturedPixel(FrameCapture capture, int x, int y) {
        for (var region : capture.regions()) {
            if (x >= region.x && x < region.x + region.width && y >= region.y && y < region.y + region.height) {
                return region.argb[region.offset + (y - region.y) * region.stride + x - region.x];
            }
        }
        throw new AssertionError("Missing pixel " + x + "," + y);
    }

    private void resize(int w, int h) throws Exception {
        damage.reset(pixels.resize(w, h), new FramebufferDamage.Layout(w, h));
        pixels.markValid(0, 0, w, h);
    }

    private void edit(int x, int y, int w, int h, int color, long at) {
        for (int row = y; row < y + h; row++)
            Arrays.fill(pixels.pixels(), row * pixels.width() + x, row * pixels.width() + x + w, color);
        damage.mark(new DecodeResult(EncodingId.RAW, x, y, w, h, 2L * w * h, 0, 0, 2L * w * h), at);
    }

    private FrameCapture capture(boolean baseline, boolean snapshot) {
        pixels.lock();
        try {
            long now = System.nanoTime();
            var frame = FrameMetadata.trusted(1, pixels.generation(), pixels.nextSequence(),
                    now, now, true, false, true, 0);
            var reason = snapshot ? Cause.RECOVERY_SNAPSHOT : baseline ? Cause.INITIAL_BASELINE : null;
            var lease = damage.reserve(pixels.generation(), baseline || snapshot, snapshot);
            if (lease == null) return null;
            var plan = damage.plan(lease, reason, metrics.timings());
            if (!damage.prepare(lease, plan, metrics.timings())) {
                damage.release(lease, false, metrics.timings(), null);
                return null;
            }
            return damage.copy(pixels, frame, lease, plan, metrics.timings(), wakes::incrementAndGet);
        } finally {
            pixels.unlock();
        }
    }
}
