package io.github.externalvnc.repo.manager.rfb;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

public class PixelBufferPoolTest {
    @Test public void patchCapacityIsSharedAcrossSizesAndTrimEvictsIdleStorage() {
        var pool = new PixelBufferPool(1024 * 1024);
        var first = pool.reserve(100, false);
        assertEquals(128, first.capacity);
        assertEquals(512, pool.resources().reservedBytes());
        assertNull(pool.reserve(60, false));
        int[] array = materialize(pool, first);
        assertEquals(512, pool.resources().leasedBytes());
        pool.release(first, true);
        assertEquals(512, pool.resources().idleBytes());
        var smaller = pool.reserve(80, false);
        assertTrue(smaller.reused);
        assertSame(array, smaller.array);
        pool.release(first, false);
        assertEquals(512, pool.resources().leasedBytes());
        pool.release(smaller, true);
        pool.clearIdle();
        assertEquals(0, pool.resources().idleBytes());
        assertThrows(IllegalStateException.class, () -> pool.materialized(first, array));

        var nearLimit = pool.reserve(43_680, false);
        assertEquals(43_680, nearLimit.capacity);
        pool.release(nearLimit, false);
        var oversized = pool.reserve(48 * 1024, false);
        materialize(pool, oversized);
        pool.release(oversized, true);
        assertEquals(0, pool.resources().idleBytes());
    }

    @Test public void admitsReusableLargePartialStorageAlongsideTheCompleteBaselineAt256MiB() {
        var pool = new PixelBufferPool(256L * 1024 * 1024);
        int pixels = 3840 * 2160;
        long canonicalBytes = 4L * pixels;
        assertTrue(pool.reserveGeometry(canonicalBytes));
        pool.commitGeometry(canonicalBytes);
        var baseline = pool.reserve(pixels, true);
        materialize(pool, baseline);
        pool.release(baseline, true);

        var patch = pool.reserve(4 * 1024 * 1024, false);
        int[] storage = materialize(pool, patch);
        pool.release(patch, true);
        assertEquals(canonicalBytes + patch.bytes(), pool.resources().idleBytes());

        var next = pool.reserve(patch.capacity - 640, false);
        assertTrue(next.reused);
        assertSame(storage, next.array);
        assertTrue(pool.resources().canonicalBytes() + pool.resources().idleBytes() + pool.resources().leasedBytes()
                <= pool.resources().budgetBytes());
        pool.release(next, true);
    }

    @Test public void resizeAccountsForPendingAndRetiredStorageUntilBothOwnersRelease() {
        var pool = new PixelBufferPool(1024 * 1024);
        assertFalse(pool.reserveGeometry(600_000));
        assertTrue(pool.reserveGeometry(180_000));
        assertEquals(180_000, pool.resources().reservedBytes());
        pool.commitGeometry(180_000);
        var old = pool.reserve(40_000, true);
        materialize(pool, old);
        assertFalse(pool.reserveGeometry(321_000));
        assertTrue(pool.reserveGeometry(290_000));
        pool.commitGeometry(290_000);
        assertEquals(340_000, pool.resources().retiredBytes());
        pool.release(old, true);
        assertEquals(0, pool.resources().idleBytes());
        assertNull(pool.reserve(72_500, true));
        pool.readerFinished();
        var fresh = pool.reserve(72_500, true);
        materialize(pool, fresh);
        pool.release(fresh, true);
        assertEquals(0, pool.resources().idleBytes()); // Above the idle retention allowance.
        assertTrue(pool.reserveGeometry(1_000));
        pool.cancelGeometry();
        assertEquals(0, pool.resources().reservedBytes());
        pool.close();
        assertEquals(290_000, pool.resources().retiredBytes());
    }

    @Test public void combinedDesktopFitsAt256MiBAndFullRetentionRequiresTheSameShape() {
        var pool = new PixelBufferPool(256L * 1024 * 1024);
        int combinedPixels = 4740 * 2160;
        assertTrue(pool.reserveGeometry(4L * combinedPixels));
        pool.commitGeometry(4L * combinedPixels);
        var ticket = pool.reserve(combinedPixels, true);
        assertEquals(combinedPixels, ticket.capacity);
        assertEquals(4L * combinedPixels, pool.resources().reservedBytes());
        pool.release(ticket, false);

        var normal = pool.reserve(200, true);
        int[] stored = materialize(pool, normal);
        pool.release(normal, true);
        var reused = pool.reserve(200, true);
        assertTrue(reused.reused);
        assertSame(stored, reused.array);
        pool.release(reused, true);
        var newShape = pool.reserve(199, true);
        assertFalse(newShape.reused);
        pool.release(newShape, true);
    }

    @Test public void nativeScratchIsChargedUntilReaderStopsAndPreservesBaselineCapacity() {
        var pool = new PixelBufferPool(1024 * 1024);
        assertFalse(pool.reserveCodecScratch(0));
        assertTrue(pool.reserveGeometry(160_000));
        pool.commitGeometry(160_000);
        var full = pool.reserve(40_000, true);
        materialize(pool, full);
        pool.release(full, true);
        var patch = pool.reserve(40_000, false);
        materialize(pool, patch);
        pool.release(patch, true);
        assertTrue(pool.resources().idleBytes() > 300_000);
        assertFalse(pool.reserveCodecScratch(400_000));
        assertTrue(pool.reserveCodecScratch(200_000));
        assertEquals(0, pool.resources().idleBytes());
        assertEquals(200_000, pool.resources().reservedBytes());
        assertFalse(pool.reserveCodecScratch(1));
        assertFalse(pool.reserveGeometry(230_000));
        var baseline = pool.reserve(40_000, true);
        assertTrue(baseline != null);
        materialize(pool, baseline);
        assertFalse(pool.reserveGeometry(210_000));
        pool.release(baseline, false);
        assertTrue(pool.reserveGeometry(210_000));
        pool.cancelGeometry();
        pool.close();
        assertFalse(pool.reserveCodecScratch(1));
        assertEquals(200_000, pool.resources().reservedBytes());
        pool.readerStopped();
        assertEquals(0, pool.resources().reservedBytes());
    }

    @Test public void retiredGeometryAndCaptureMayBlockScratchWithoutOvercommitting() {
        var pool = new PixelBufferPool(1024 * 1024);
        assertTrue(pool.reserveGeometry(160_000));
        pool.commitGeometry(160_000);
        var active = pool.reserve(40_000, true);
        materialize(pool, active);
        assertTrue(pool.reserveGeometry(220_000));
        pool.commitGeometry(220_000);
        assertFalse(pool.reserveCodecScratch(150_000));
        pool.readerFinished();
        assertTrue(pool.reserveCodecScratch(150_000));
        pool.release(active, false);
        pool.close();
        pool.readerStopped();
        assertEquals(0, pool.resources().reservedBytes());
    }

    private static int[] materialize(PixelBufferPool pool, PixelBufferPool.Ticket ticket) {
        int[] array = new int[ticket.capacity];
        pool.materialized(ticket, array);
        return array;
    }
}
