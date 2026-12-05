package io.github.externalvnc.repo.manager.rfb;

import io.github.externalvnc.common.FrameCapture;
import io.github.externalvnc.common.FrameMetadata;
import io.github.externalvnc.common.FrameRegion;
import io.github.externalvnc.common.SessionMetrics;
import io.github.externalvnc.repo.manager.rfb.codec.DecodeResult;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.BitSet;
import java.util.List;

/** Tracks changes before taking pixel copies. The framebuffer lock protects every copy. */
final class FramebufferDamage {
    private static final int TILE = 32;
    private static final int MAX_PATCHES = 128;
    private static final int MAX_POOL_BYTES = 2 * 1024 * 1024;
    private static final int MAX_POOL_ARRAYS = 32;
    private static final int MAX_PATCH_BYTES = 256 * 1024;

    private final ArrayDeque<int[]> pool = new ArrayDeque<>();
    private BitSet pending = new BitSet();
    private BitSet borrowed = new BitSet();
    private int pooledBytes;
    private int columns, rows, width, height;
    private long generation, lease, nextLease;
    private long pendingSince, borrowedSince;
    private boolean closed;

    private record Rect(int x, int y, int width, int height) {
        int pixels() { return width * height; }
    }

    private record Reservation(long lease, BitSet tiles) { }

    synchronized void reset(long next, int w, int h) {
        generation = next;
        width = w;
        height = h;
        columns = (w + TILE - 1) / TILE;
        rows = (h + TILE - 1) / TILE;
        pending.clear();
        pendingSince = 0;
        pool.clear();
        pooledBytes = 0;
    }

    synchronized void mark(DecodeResult result, long now) {
        if (result.dirtyRects().isEmpty()) {
            mark(result.x(), result.y(), result.width(), result.height(), now);
            return;
        }
        for (var rect : result.dirtyRects()) mark(rect.x(), rect.y(), rect.width(), rect.height(), now);
    }

    private void mark(int x, int y, int w, int h, long now) {
        if (closed || w <= 0 || h <= 0 || columns <= 0) return;
        int start = x / TILE, end = (x + w - 1) / TILE + 1;
        for (int row = y / TILE; row <= (y + h - 1) / TILE; row++) {
            pending.set(row * columns + start, row * columns + end);
        }
        if (pendingSince == 0) pendingSince = now;
    }

    synchronized int pendingPixels() {
        return Math.min(width * height, pending.cardinality() * TILE * TILE);
    }

    synchronized long pendingSince() { return pendingSince; }

    FrameCapture capture(FramebufferState source, FrameMetadata metadata, boolean baseline,
                         boolean localSnapshot, SessionMetrics metrics, Runnable wake) {
        Reservation reservation = reserve(source.generation(), baseline, localSnapshot);
        if (reservation == null) return null;
        long owner = reservation.lease();
        var regions = new ArrayList<FrameRegion>();
        long start = System.nanoTime();
        try {
            List<Rect> rectangles = baseline ? List.of() : patches(reservation.tiles());
            long pixels = rectangles.stream().mapToLong(Rect::pixels).sum();
            if (baseline || pixels * 4 >= (long) width * height * 3) {
                int[] image = source.pixels().clone();
                metrics.timings().recordPixelCopy(image.length, System.nanoTime() - start, true, baseline);
                return new FrameCapture(metadata, width, height, image, null,
                        applied -> release(owner, metadata.frameGeneration(), regions, applied, wake));
            }
            for (Rect rect : rectangles) {
                int[] array = borrow(rect.pixels());
                regions.add(new FrameRegion(rect.x(), rect.y(), rect.width(), rect.height(), array));
                source.copyRegion(rect.x(), rect.y(), rect.width(), rect.height(), array);
            }
            metrics.timings().recordPixelCopy(pixels, System.nanoTime() - start, false, false);
            return new FrameCapture(metadata, width, height, null, List.copyOf(regions),
                    applied -> release(owner, metadata.frameGeneration(), regions, applied, wake));
        } catch (RuntimeException failure) {
            release(owner, metadata.frameGeneration(), regions, false, wake);
            throw failure;
        }
    }

    private synchronized Reservation reserve(long expected, boolean baseline, boolean localSnapshot) {
        if (closed || generation != expected || lease != 0 || (!baseline && pending.isEmpty())) return null;
        if (!localSnapshot) {
            BitSet previous = borrowed;
            borrowed = pending;
            pending = previous;
            borrowedSince = pendingSince;
            pendingSince = 0L;
        }
        lease = ++nextLease;
        return new Reservation(lease, borrowed);
    }

    private void release(long owner, long expected, List<FrameRegion> regions, boolean applied, Runnable wake) {
        boolean remaining;
        synchronized (this) {
            if (lease != owner) return;
            if (!closed && generation == expected) {
                if (!applied && !borrowed.isEmpty()) {
                    pending.or(borrowed);
                    pendingSince = pendingSince == 0 ? borrowedSince : Math.min(pendingSince, borrowedSince);
                }
                for (FrameRegion region : regions) recycle(region.argb);
            }
            borrowed.clear();
            borrowedSince = 0;
            lease = 0;
            remaining = !closed && !pending.isEmpty();
        }
        if (remaining) wake.run();
    }

    private List<Rect> patches(BitSet tiles) {
        var patches = new ArrayList<Rect>();
        for (int bit = tiles.nextSetBit(0); bit >= 0; ) {
            int row = bit / columns, x = bit % columns;
            int end = Math.min((row + 1) * columns, tiles.nextClearBit(bit));
            Rect next = bounds(x, row, end - row * columns, row + 1);
            int last = patches.size() - 1;
            if (last >= 0 && extendsDown(patches.get(last), next)) {
                Rect above = patches.get(last);
                patches.set(last, new Rect(above.x(), above.y(), above.width(), above.height() + next.height()));
            } else {
                patches.add(next);
                if (patches.size() > MAX_PATCHES) return bands(tiles);
            }
            bit = tiles.nextSetBit(end);
        }
        return patches;
    }

    private static boolean extendsDown(Rect above, Rect below) {
        return above.x() == below.x() && above.width() == below.width()
                && above.y() + above.height() == below.y();
    }

    private List<Rect> bands(BitSet tiles) {
        var patches = new ArrayList<Rect>();
        int step = (rows + MAX_PATCHES - 1) / MAX_PATCHES;
        for (int row = 0; row < rows; row += step) {
            int lastRow = Math.min(rows, row + step);
            int first = columns, last = 0;
            for (int line = row; line < lastRow; line++) {
                int start = line * columns;
                int bit = tiles.nextSetBit(start);
                if (bit >= start && bit < start + columns) {
                    first = Math.min(first, bit - start);
                    last = Math.max(last, tiles.previousSetBit(start + columns - 1) - start + 1);
                }
            }
            if (last > first) patches.add(bounds(first, row, last, lastRow));
        }
        return patches;
    }

    private Rect bounds(int left, int top, int right, int bottom) {
        int x = left * TILE, y = top * TILE;
        return new Rect(x, y, Math.min(width, right * TILE) - x, Math.min(height, bottom * TILE) - y);
    }

    private synchronized int[] borrow(int length) {
        var available = pool.iterator();
        while (available.hasNext()) {
            int[] array = available.next();
            if (array.length == length) {
                available.remove();
                pooledBytes -= length * Integer.BYTES;
                return array;
            }
        }
        return new int[length];
    }

    private void recycle(int[] array) {
        int bytes = array.length * Integer.BYTES;
        if (bytes > MAX_PATCH_BYTES || pooledBytes + bytes > MAX_POOL_BYTES || pool.size() >= MAX_POOL_ARRAYS)
            return;
        pool.addLast(array);
        pooledBytes += bytes;
    }

    synchronized void close() {
        closed = true;
        pending.clear();
        pool.clear();
        pooledBytes = 0;
        pendingSince = 0L;
    }
}
