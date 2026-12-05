package io.github.externalvnc.repo.manager.rfb;

import io.github.externalvnc.common.FrameCapture;
import io.github.externalvnc.common.FrameMetadata;
import io.github.externalvnc.common.FrameRegion;
import io.github.externalvnc.common.SessionMetrics;
import io.github.externalvnc.repo.manager.rfb.DamageTiles.Rect;
import io.github.externalvnc.repo.manager.rfb.codec.DecodeResult;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;

/** Tracks changes before taking pixel copies. The framebuffer lock protects every copy. */
final class FramebufferDamage {
    private static final int TILE = DamageTiles.SIZE;
    private static final int MAX_PATCHES = 128;
    private static final int MAX_POOL_BYTES = 2 * 1024 * 1024;
    private static final int MAX_POOL_ARRAYS = 32;
    private static final int MAX_PATCH_BYTES = 256 * 1024;

    private final ArrayDeque<int[]> pool = new ArrayDeque<>();
    private DamageTiles pending, spare, borrowed;
    private int pooledBytes;
    private int width, height;
    private long generation, lease, nextLease;
    private long pendingSince, borrowedSince;
    private boolean closed;

    private record Reservation(long lease, DamageTiles tiles) { }

    synchronized void reset(long next, int w, int h) {
        if (closed) return;
        generation = next;
        width = w;
        height = h;
        pending = new DamageTiles(w, h);
        spare = new DamageTiles(w, h);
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
        if (closed || pending == null || w <= 0 || h <= 0) return;
        pending.mark(x, y, w, h);
        if (pendingSince == 0) pendingSince = now;
    }

    synchronized int pendingPixels() { return pending == null ? 0 : pending.pixels(); }

    synchronized long pendingSince() { return pendingSince; }

    FrameCapture capture(FramebufferState source, FrameMetadata metadata, boolean baseline,
                         boolean localSnapshot, SessionMetrics metrics, Runnable wake) {
        Reservation reservation = reserve(source.generation(), baseline, localSnapshot);
        if (reservation == null) return null;
        long owner = reservation.lease();
        var regions = new ArrayList<FrameRegion>();
        long start = System.nanoTime();
        try {
            if (baseline || fullArea(reservation.tiles().pixels()))
                return fullCapture(source, metadata, baseline, metrics, owner, regions, start, wake);
            List<Rect> rectangles = patches(reservation.tiles());
            long pixels = rectangles.stream().mapToLong(Rect::pixels).sum();
            if (fullArea(pixels))
                return fullCapture(source, metadata, false, metrics, owner, regions, start, wake);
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

    private boolean fullArea(long pixels) { return pixels * 4 >= (long) width * height * 3; }

    private FrameCapture fullCapture(FramebufferState source, FrameMetadata metadata, boolean baseline,
                                     SessionMetrics metrics, long owner, List<FrameRegion> regions, long start,
                                     Runnable wake) {
        int[] image = source.pixels().clone();
        metrics.timings().recordPixelCopy(image.length, System.nanoTime() - start, true, baseline);
        return new FrameCapture(metadata, width, height, image, null,
                applied -> release(owner, metadata.frameGeneration(), regions, applied, wake));
    }

    private synchronized Reservation reserve(long expected, boolean baseline, boolean localSnapshot) {
        if (closed || pending == null || generation != expected || lease != 0
                || (!baseline && pending.empty())) return null;
        if (!localSnapshot) {
            borrowed = pending;
            pending = spare;
            spare = null;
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
                releaseTiles(applied);
                for (FrameRegion region : regions) recycle(region.argb);
            }
            borrowed = null;
            borrowedSince = 0;
            lease = 0;
            remaining = !closed && !pending.empty();
        }
        if (remaining) wake.run();
    }

    private void releaseTiles(boolean applied) {
        if (borrowed == null) return;
        if (!applied && !borrowed.empty()) {
            pending.merge(borrowed);
            pendingSince = pendingSince == 0 ? borrowedSince : Math.min(pendingSince, borrowedSince);
        }
        borrowed.clear();
        spare = borrowed;
    }

    private List<Rect> patches(DamageTiles tiles) {
        var patches = new ArrayList<Rect>();
        Rect run = null;
        for (int bit = tiles.next(0); bit >= 0; bit = tiles.next(bit + 1)) {
            Rect next = tiles.rectangle(bit);
            if (run != null && run.touchesRight(next)) {
                run = run.joinRight(next);
                continue;
            }
            if (run != null) appendRun(patches, run);
            if (patches.size() > MAX_PATCHES) return bands(tiles);
            run = next;
        }
        if (run != null) appendRun(patches, run);
        return patches.size() > MAX_PATCHES ? bands(tiles) : patches;
    }

    private static void appendRun(List<Rect> patches, Rect run) {
        int last = patches.size() - 1;
        if (last >= 0 && patches.get(last).touchesBelow(run))
            patches.set(last, patches.get(last).joinBelow(run));
        else patches.add(run);
    }

    private List<Rect> bands(DamageTiles tiles) {
        var patches = new ArrayList<Rect>();
        int rows = tiles.rows(), columns = tiles.columns();
        int step = (rows + MAX_PATCHES - 1) / MAX_PATCHES;
        for (int row = 0; row < rows; row += step) {
            int lastRow = Math.min(rows, row + step);
            int first = columns, last = 0;
            for (int line = row; line < lastRow; line++) {
                int start = line * columns;
                int bit = tiles.next(start);
                if (bit >= start && bit < start + columns) {
                    first = Math.min(first, bit - start);
                    last = Math.max(last, tiles.preceding(start + columns - 1) - start + 1);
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
        pending = spare = null;
        pool.clear();
        pooledBytes = 0;
        pendingSince = 0L;
    }
}
