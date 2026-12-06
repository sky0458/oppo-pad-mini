package io.github.externalvnc.repo.manager.rfb;

import io.github.externalvnc.common.FrameCapture;
import io.github.externalvnc.common.FrameMetadata;
import io.github.externalvnc.common.FrameRegion;
import io.github.externalvnc.common.PixelCopyStats.Cause;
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
    private record Plan(List<Rect> rectangles, Cause cause) { }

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
        if (closed || pending == null || !result.updatesPixels()) return;
        if (result.tileWrites() != null) {
            result.tileWrites().forEachRun(pending::markWritten);
            for (var bound : result.dirtyRects()) pending.markBounds(bound.x(), bound.y(), bound.width(), bound.height());
        } else if (result.dirtyRects().isEmpty()) {
            pending.mark(result.x(), result.y(), result.width(), result.height());
        } else {
            for (var rect : result.dirtyRects()) pending.mark(rect.x(), rect.y(), rect.width(), rect.height());
        }
        if (pendingSince == 0 && !pending.empty()) pendingSince = now;
    }

    synchronized int pendingPixels() { return pending == null ? 0 : pending.pixels(); }

    synchronized long pendingSince() { return pendingSince; }

    FrameCapture capture(FramebufferState source, FrameMetadata metadata, Cause baseline,
                         boolean localSnapshot, SessionMetrics metrics, Runnable wake) {
        Reservation reservation = reserve(source.generation(), baseline != null, localSnapshot);
        if (reservation == null) return null;
        long owner = reservation.lease();
        var regions = new ArrayList<FrameRegion>();
        long start = System.nanoTime();
        try {
            DamageTiles tiles = reservation.tiles();
            int actual = tiles == null ? 0 : tiles.writtenPixels();
            if (baseline != null)
                return fullCapture(source, metadata, baseline, actual, source.pixels().length, metrics, owner, start, wake);
            if (fullArea(tiles.pixels())) {
                Cause cause = fullArea(actual) ? Cause.DAMAGE_COVERAGE_THRESHOLD : Cause.DAMAGE_BOUNDING_EXPANSION;
                return fullCapture(source, metadata, cause, actual, tiles.pixels(), metrics, owner, start, wake);
            }
            Plan plan = patches(tiles);
            long pixels = plan.rectangles().stream().mapToLong(Rect::pixels).sum();
            if (fullArea(pixels))
                return fullCapture(source, metadata, Cause.PATCH_COUNT_OVERFLOW, actual, pixels, metrics, owner, start, wake);
            for (Rect rect : plan.rectangles()) {
                int[] array = borrow(rect.pixels(), metrics);
                regions.add(new FrameRegion(rect.x(), rect.y(), rect.width(), rect.height(), array));
                source.copyRegion(rect.x(), rect.y(), rect.width(), rect.height(), array);
            }
            metrics.timings().capturePixels(plan.cause(), actual, pixels, pixels, System.nanoTime() - start);
            return new FrameCapture(metadata, width, height, null, List.copyOf(regions),
                    applied -> release(owner, metadata.frameGeneration(), regions, applied, wake));
        } catch (RuntimeException failure) {
            release(owner, metadata.frameGeneration(), regions, false, wake);
            throw failure;
        }
    }

    private boolean fullArea(long pixels) { return pixels * 4 >= (long) width * height * 3; }

    private FrameCapture fullCapture(FramebufferState source, FrameMetadata metadata, Cause cause,
                                     long actual, long planned, SessionMetrics metrics, long owner, long start, Runnable wake) {
        int[] image = source.pixels().clone();
        metrics.timings().captureBuffer(image.length, true, false);
        metrics.timings().capturePixels(cause, actual, planned, image.length, System.nanoTime() - start);
        return new FrameCapture(metadata, width, height, image, null,
                applied -> release(owner, metadata.frameGeneration(), List.of(), applied, wake));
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

    private Plan patches(DamageTiles tiles) {
        var patches = new ArrayList<Rect>();
        Rect run = null;
        for (int bit = tiles.next(0); bit >= 0; bit = tiles.next(bit + 1)) {
            Rect next = tiles.rectangle(bit);
            if (run != null && run.touchesRight(next)) {
                run = run.joinRight(next);
                continue;
            }
            if (run != null) appendRun(patches, run);
            if (patches.size() > MAX_PATCHES) return new Plan(bands(tiles), Cause.BANDS);
            run = next;
        }
        if (run != null) appendRun(patches, run);
        return patches.size() > MAX_PATCHES ? new Plan(bands(tiles), Cause.BANDS) : new Plan(patches, Cause.MERGED_PATCHES);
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

    private synchronized int[] borrow(int length, SessionMetrics metrics) {
        var available = pool.iterator();
        while (available.hasNext()) {
            int[] array = available.next();
            if (array.length == length) {
                available.remove();
                pooledBytes -= length * Integer.BYTES;
                metrics.timings().captureBuffer(length, false, true);
                return array;
            }
        }
        metrics.timings().captureBuffer(length, false, false);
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
