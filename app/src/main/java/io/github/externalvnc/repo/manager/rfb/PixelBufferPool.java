package io.github.externalvnc.repo.manager.rfb;

import java.util.ArrayDeque;

/** Idle capture arrays. Access is serialized by the damage owner's monitor. */
final class PixelBufferPool {
    private static final int MAX_PATCH_BYTES = 256 * 1024;
    private static final int MAX_PATCH_POOL_BYTES = 2 * 1024 * 1024;
    private static final int MAX_PATCH_ARRAYS = 32;
    private static final long MAX_FULL_BYTES = 48L * 1024 * 1024;

    private final ArrayDeque<int[]> patches = new ArrayDeque<>();
    private final long fullBudgetBytes;
    private int patchBytes;
    private int[] full;

    PixelBufferPool(long heapBytes) {
        fullBudgetBytes = Math.min(MAX_FULL_BYTES, heapBytes / 8);
    }

    int[] take(int length, boolean fullFrame) {
        if (fullFrame) {
            int[] result = full;
            full = null;
            return result != null && result.length == length ? result : null;
        }
        var available = patches.iterator();
        while (available.hasNext()) {
            int[] array = available.next();
            if (array.length == length) {
                available.remove();
                patchBytes -= length * Integer.BYTES;
                return array;
            }
        }
        return null;
    }

    void recycle(int[] array, boolean fullFrame) {
        int bytes = array.length * Integer.BYTES;
        if (fullFrame) {
            if (bytes <= fullBudgetBytes) full = array;
            return;
        }
        if (bytes > MAX_PATCH_BYTES || patchBytes + bytes > MAX_PATCH_POOL_BYTES || patches.size() >= MAX_PATCH_ARRAYS)
            return;
        patches.addLast(array);
        patchBytes += bytes;
    }

    int idleBytes() { return patchBytes + (full == null ? 0 : full.length * Integer.BYTES); }

    void clear() {
        full = null;
        patches.clear();
        patchBytes = 0;
    }
}
