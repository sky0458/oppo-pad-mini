package io.github.externalvnc.repo.manager.rfb;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import io.github.externalvnc.common.PixelCopyStats.Cause;
import java.util.BitSet;
import org.junit.Test;

public class PatchPlannerTest {
    @Test public void oddWidthRunsRemainInsideTheFramebufferAndDeduplicateOverlaps() {
        int width = 637, height = 371;
        var writes = new DamageTiles(width, height);
        writes.mark(0, 0, 0, 1);
        writes.mark(0, 0, 1, -1);
        assertTrue(writes.empty());
        writes.mark(0, 0, 2, 4);
        writes.mark(0, 2, 2, 4);
        writes.mark(630, 361, 7, 10);
        var plan = new PatchPlanner(width, height).plan(writes, writes.pixels());
        assertEquals(Cause.EXACT_PATCHES, plan.cause());
        assertEquals(82, plan.pixels());
        assertPlanCovers(writes, plan, width, height);
    }

    @Test public void sparseEditsCanUseEitherAxisOrTwoDimensionalCells() {
        int width = 1279, height = 721;
        var planner = new PatchPlanner(width, height);
        for (int mode = 0; mode < 3; mode++) {
            var writes = new DamageTiles(width, height);
            for (int y = 0; y < height; y += 11) {
                for (int x = 0; x < width; x += 43) {
                    int left = mode == 1 ? x + y % 17 : x;
                    int top = mode == 0 ? y + x % 7 : y;
                    if (left < width && top < height) writes.mark(left, top, 1, 1);
                }
            }
            var plan = planner.plan(writes, writes.pixels());
            assertTrue(plan.rectangles().size() <= 128);
            assertPlanCovers(writes, plan, width, height);
        }
    }

    @Test public void denseDamageAndTwoWaysToExhaustPatchCostUseOneFullCopy() {
        var dense = new DamageTiles(100, 100);
        dense.mark(0, 0, 100, 77);
        assertEquals(Cause.DAMAGE_COVERAGE_THRESHOLD, new PatchPlanner(100, 100).plan(dense, dense.pixels()).cause());

        var tiny = new DamageTiles(8, 8);
        markCorners(tiny, 8);
        assertEquals(Cause.DAMAGE_BOUNDING_EXPANSION, new PatchPlanner(8, 8).plan(tiny, tiny.pixels()).cause());

        int size = 160;
        var fragmented = new DamageTiles(size, size);
        for (int y = 0; y < size; y++) {
            for (int x = 0; x < size; x++) {
                if (x % 8 == 0 || x % 8 == 7 || y % 8 == 0 || y % 8 == 7) fragmented.mark(x, y, 1, 1);
            }
        }
        assertEquals(Cause.PATCH_COUNT_OVERFLOW, new PatchPlanner(size, size).plan(fragmented, fragmented.pixels()).cause());
    }

    private static void markCorners(DamageTiles writes, int size) {
        writes.mark(0, 0, 1, 1);
        writes.mark(size - 1, 0, 1, 1);
        writes.mark(0, size - 1, 1, 1);
        writes.mark(size - 1, size - 1, 1, 1);
    }

    private static void assertPlanCovers(DamageTiles writes, PatchPlanner.Plan plan, int width, int height) {
        var copied = new BitSet(width * height);
        for (var patch : plan.rectangles()) {
            assertTrue(patch.x() >= 0 && patch.x() + patch.width() <= width);
            assertTrue(patch.y() >= 0 && patch.y() + patch.height() <= height);
            for (int row = patch.y(); row < patch.y() + patch.height(); row++) {
                int start = row * width + patch.x();
                int end = start + patch.width();
                int previous = copied.nextSetBit(start);
                assertTrue(previous == -1 || previous >= end);
                copied.set(start, end);
            }
        }
        for (int pixel = writes.next(0); pixel >= 0; pixel = writes.next(pixel + 1)) assertTrue(copied.get(pixel));
        assertEquals(plan.pixels(), copied.cardinality());
    }
}
