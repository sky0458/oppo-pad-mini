package io.github.externalvnc.repo.manager.rfb;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;

import org.junit.Test;

public class PixelBufferPoolTest {
    @Test public void idleFullSlotRespectsHeapBudgetAndExactLength() {
        var pool = new PixelBufferPool(1024 * 1024);
        int[] fits = new int[32 * 1024];
        pool.recycle(new int[fits.length + 1], true);
        assertNull(pool.take(fits.length + 1, true));
        pool.recycle(fits, true);
        assertEquals(128 * 1024, pool.idleBytes());
        assertNull(pool.take(fits.length - 1, true));
        assertEquals(0, pool.idleBytes());
        pool.recycle(fits, true);
        assertSame(fits, pool.take(fits.length, true));
        assertNull(pool.take(fits.length, true));
    }

    @Test public void patchBytesAreBoundedIndependentOfTheNumberOfSlots() {
        var pool = new PixelBufferPool(256L * 1024 * 1024);
        int[] patch = new int[64 * 1024];
        pool.recycle(new int[patch.length + 1], false);
        for (int i = 0; i < 9; i++) pool.recycle(new int[patch.length], false);
        assertEquals(2 * 1024 * 1024, pool.idleBytes());
        assertNull(pool.take(patch.length - 1, false));
        pool.clear();
        assertEquals(0, pool.idleBytes());
    }
}
