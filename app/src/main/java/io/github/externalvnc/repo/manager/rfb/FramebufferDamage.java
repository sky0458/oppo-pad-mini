package io.github.externalvnc.repo.manager.rfb;

import io.github.externalvnc.common.FrameCapture;
import io.github.externalvnc.common.FrameMetadata;
import io.github.externalvnc.common.FrameRegion;
import io.github.externalvnc.common.PixelCopyStats.Cause;
import io.github.externalvnc.common.SessionMetrics;
import io.github.externalvnc.repo.manager.rfb.codec.DecodeResult;
import java.util.ArrayList;
import java.util.List;

/** Tracks changes before taking pixel copies. The framebuffer lock protects every copy. */
final class FramebufferDamage {
    private final PixelBufferPool buffers;
    private DamageTiles pending, spare;
    private PatchPlanner planner;
    private long generation, poolVersion, pendingSince;
    private Lease inFlight;
    private boolean closed;

    private static final class Lease {
        final long generation, poolVersion, since;
        final DamageTiles tiles;
        final PatchPlanner planner;
        int[] full;
        List<FrameRegion> regions;

        Lease(long generation, long poolVersion, long since, DamageTiles tiles, PatchPlanner planner) {
            this.generation = generation;
            this.poolVersion = poolVersion;
            this.since = since;
            this.tiles = tiles;
            this.planner = planner;
        }
    }

    FramebufferDamage() { this(Runtime.getRuntime().maxMemory()); }

    FramebufferDamage(long heapBytes) { buffers = new PixelBufferPool(heapBytes); }

    synchronized void reset(long next, int w, int h) {
        if (closed) return;
        generation = next;
        pending = new DamageTiles(w, h);
        spare = new DamageTiles(w, h);
        planner = new PatchPlanner(w, h);
        pendingSince = 0;
        trimBuffers();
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
        Lease lease = reserve(source.generation(), baseline != null, localSnapshot);
        if (lease == null) return null;
        boolean handedOff = false;
        try {
            copy(source, lease, baseline, metrics.timings());
            var capture = new FrameCapture(metadata, source.width(), source.height(), lease.full, lease.regions,
                    applied -> release(lease, applied, metrics.timings(), wake));
            handedOff = true;
            return capture;
        } finally {
            if (!handedOff) release(lease, false, metrics.timings(), wake);
        }
    }

    private void copy(FramebufferState source, Lease lease, Cause baseline, SessionMetrics.FrameTimings timings) {
        long planning = System.nanoTime();
        int actual = lease.tiles == null ? 0 : lease.tiles.pixels();
        var plan = baseline == null ? lease.planner.plan(lease.tiles, actual)
                : new PatchPlanner.Plan(baseline, source.pixels().length, List.of());
        long started = System.nanoTime();
        timings.recordStage(SessionMetrics.Stage.PIXEL_PLAN, started - planning);
        int copied;
        if (plan.cause().full()) {
            int[] canonical = source.pixels();
            lease.full = borrow(canonical.length, true, timings);
            System.arraycopy(canonical, 0, lease.full, 0, canonical.length);
            copied = canonical.length;
        } else {
            copyRegions(source, lease, plan, timings);
            copied = plan.pixels();
        }
        timings.capturePixels(plan.cause(), actual, plan.pixels(), copied, System.nanoTime() - started);
    }

    private void copyRegions(FramebufferState source, Lease lease, PatchPlanner.Plan plan,
                             SessionMetrics.FrameTimings timings) {
        lease.regions = new ArrayList<>(plan.rectangles().size());
        for (var rect : plan.rectangles()) {
            int[] array = borrow(rect.pixels(), false, timings);
            lease.regions.add(new FrameRegion(rect.x(), rect.y(), rect.width(), rect.height(), array));
            source.copyRegion(rect.x(), rect.y(), rect.width(), rect.height(), array);
        }
        lease.regions = List.copyOf(lease.regions);
    }

    private int[] borrow(int length, boolean full, SessionMetrics.FrameTimings timings) {
        int[] array;
        synchronized (this) { array = buffers.take(length, full); }
        if (array != null) {
            timings.captureBuffer(length, full, true);
            return array;
        }
        array = new int[length];
        timings.captureBuffer(length, full, false);
        return array;
    }

    private synchronized Lease reserve(long expected, boolean baseline, boolean localSnapshot) {
        if (closed || pending == null || generation != expected || inFlight != null
                || (!baseline && pending.empty())) return null;
        Lease lease = new Lease(generation, poolVersion, pendingSince,
                localSnapshot ? null : pending, planner);
        if (!localSnapshot) {
            pending = spare;
            spare = null;
            pendingSince = 0L;
        }
        inFlight = lease;
        return lease;
    }

    private void release(Lease lease, boolean applied, SessionMetrics.FrameTimings timings, Runnable wake) {
        boolean remaining;
        int idle;
        synchronized (this) {
            if (inFlight != lease) return;
            if (!closed && generation == lease.generation) {
                releaseTiles(lease, applied);
                if (poolVersion == lease.poolVersion) recycle(lease);
            }
            inFlight = null;
            remaining = !closed && !pending.empty();
            idle = buffers.idleBytes();
        }
        timings.capturePoolIdle(idle);
        if (remaining) wake.run();
    }

    private void recycle(Lease lease) {
        if (lease.full != null) buffers.recycle(lease.full, true);
        if (lease.regions != null) {
            for (FrameRegion region : lease.regions) buffers.recycle(region.argb, false);
        }
    }

    private void releaseTiles(Lease lease, boolean applied) {
        if (lease.tiles == null) return;
        if (!applied && !lease.tiles.empty()) {
            pending.merge(lease.tiles);
            pendingSince = pendingSince == 0 ? lease.since : Math.min(pendingSince, lease.since);
        }
        lease.tiles.clear();
        spare = lease.tiles;
    }

    synchronized void trimBuffers() {
        poolVersion++;
        buffers.clear();
    }

    synchronized void close() {
        closed = true;
        pending = spare = null;
        planner = null;
        trimBuffers();
        pendingSince = 0L;
    }
}
