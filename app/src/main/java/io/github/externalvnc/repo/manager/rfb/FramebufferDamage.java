package io.github.externalvnc.repo.manager.rfb;

import io.github.externalvnc.common.FrameCapture;
import io.github.externalvnc.common.FrameMetadata;
import io.github.externalvnc.common.FrameRegion;
import io.github.externalvnc.common.PixelCopyStats.Cause;
import io.github.externalvnc.common.SessionMetrics;
import io.github.externalvnc.repo.manager.rfb.codec.DecodeResult;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;

/** Tracks changes before taking pixel copies. The framebuffer lock protects every copy. */
final class FramebufferDamage {
    private static final int MAX_POOL_BYTES = 2 * 1024 * 1024;
    private static final int MAX_POOL_ARRAYS = 32;
    private static final int MAX_PATCH_BYTES = 256 * 1024;

    private final ArrayDeque<int[]> pool = new ArrayDeque<>();
    private DamageTiles pending, spare, borrowed;
    private PatchPlanner planner;
    private int pooledBytes;
    private int width, height;
    private long generation, lease, nextLease;
    private long pendingSince, borrowedSince;
    private boolean closed;

    private record Reservation(long lease, DamageTiles tiles, PatchPlanner planner) { }

    synchronized void reset(long next, int w, int h) {
        if (closed) return;
        generation = next;
        width = w;
        height = h;
        pending = new DamageTiles(w, h);
        spare = new DamageTiles(w, h);
        planner = new PatchPlanner(w, h);
        pendingSince = 0;
        pool.clear();
        pooledBytes = 0;
    }

    synchronized void mark(DecodeResult result, long now) {
        if (closed || pending == null || !result.updatesPixels()) return;
        if (result.tileWrites() != null) {
            result.tileWrites().forEachRun(pending::mark);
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
            int actual = tiles == null ? 0 : tiles.pixels();
            if (baseline != null)
                return fullCapture(source, metadata, baseline, actual, source.pixels().length, metrics, owner, start, wake);
            PatchPlanner.Plan plan = reservation.planner().plan(tiles, actual);
            if (plan.cause().full())
                return fullCapture(source, metadata, plan.cause(), actual, plan.pixels(), metrics, owner, start, wake);
            for (var rect : plan.rectangles()) {
                int[] array = borrow(rect.pixels(), metrics);
                regions.add(new FrameRegion(rect.x(), rect.y(), rect.width(), rect.height(), array));
                source.copyRegion(rect.x(), rect.y(), rect.width(), rect.height(), array);
            }
            metrics.timings().capturePixels(plan.cause(), actual, plan.pixels(), plan.pixels(), System.nanoTime() - start);
            return new FrameCapture(metadata, width, height, null, List.copyOf(regions),
                    applied -> release(owner, metadata.frameGeneration(), regions, applied, wake));
        } catch (RuntimeException failure) {
            release(owner, metadata.frameGeneration(), regions, false, wake);
            throw failure;
        }
    }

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
        return new Reservation(lease, borrowed, planner);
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
        planner = null;
        pool.clear();
        pooledBytes = 0;
        pendingSince = 0L;
    }
}
