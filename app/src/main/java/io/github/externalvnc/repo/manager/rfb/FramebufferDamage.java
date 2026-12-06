package io.github.externalvnc.repo.manager.rfb;

import io.github.externalvnc.common.FrameCapture;
import io.github.externalvnc.common.BusinessException;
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
    private boolean closed, waitingForLease;

    private static final class Lease {
        final long generation, poolVersion, since;
        final DamageTiles tiles;
        final PatchPlanner planner;
        PixelBufferPool.Ticket ticket;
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
        poolVersion++;
        buffers.commitGeometry((long) w * h * Integer.BYTES);
    }

    void reserveGeometry(long bytes, SessionMetrics.FrameTimings timings) {
        if (!buffers.reserveGeometry(bytes)) throw new BusinessException(BusinessException.Code.FRAMEBUFFER_MEMORY_LIMIT);
        timings.captureResources(buffers.resources());
    }

    void cancelGeometry() { buffers.cancelGeometry(); }

    void readerFinished(SessionMetrics.FrameTimings timings) {
        buffers.readerFinished();
        timings.captureResources(buffers.resources());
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
        boolean budgetDeferred = false;
        try {
            if (!copy(source, lease, baseline, metrics.timings())) {
                budgetDeferred = true;
                return null;
            }
            var capture = new FrameCapture(metadata, source.width(), source.height(), lease.full, lease.regions,
                    applied -> release(lease, applied, metrics.timings(), wake));
            handedOff = true;
            return capture;
        } finally {
            if (!handedOff) release(lease, false, metrics.timings(), budgetDeferred ? null : wake);
        }
    }

    private boolean copy(FramebufferState source, Lease lease, Cause baseline, SessionMetrics.FrameTimings timings) {
        long planning = System.nanoTime();
        int actual = lease.tiles == null ? 0 : lease.tiles.pixels();
        var plan = baseline == null ? lease.planner.plan(lease.tiles, actual)
                : new PatchPlanner.Plan(baseline, source.pixels().length, List.of());
        long started = System.nanoTime();
        timings.planPixels(started - planning);
        int length = plan.cause().full() ? source.pixels().length : plan.pixels();
        int[] pixels = borrow(lease, length, plan.cause().full(), timings);
        if (pixels == null) return false;
        if (plan.cause().full()) {
            lease.full = pixels;
            System.arraycopy(source.pixels(), 0, pixels, 0, length);
        } else {
            copyRegions(source, lease, plan, pixels);
        }
        timings.capturePixels(plan.cause(), actual, plan.pixels(), length, System.nanoTime() - started);
        return true;
    }

    private void copyRegions(FramebufferState source, Lease lease, PatchPlanner.Plan plan, int[] pixels) {
        lease.regions = new ArrayList<>(plan.rectangles().size());
        int offset = 0;
        for (var rect : plan.rectangles()) {
            lease.regions.add(new FrameRegion(rect.x(), rect.y(), rect.width(), rect.height(), pixels, offset, rect.width()));
            source.copyRegion(rect.x(), rect.y(), rect.width(), rect.height(), pixels, offset);
            offset += rect.pixels();
        }
        lease.regions = List.copyOf(lease.regions);
    }

    private int[] borrow(Lease lease, int length, boolean full, SessionMetrics.FrameTimings timings) {
        lease.ticket = buffers.reserve(length, full);
        timings.captureResources(buffers.resources());
        if (lease.ticket == null) return null;
        var ticket = lease.ticket;
        try {
            if (ticket.reused == null) buffers.materialized(ticket, new int[ticket.capacity]);
        } catch (OutOfMemoryError exhausted) {
            throw new BusinessException(BusinessException.Code.FRAMEBUFFER_MEMORY_LIMIT, exhausted);
        }
        timings.captureBuffer(ticket.capacity, length, full, ticket.reused != null);
        return ticket.array;
    }

    private synchronized Lease reserve(long expected, boolean baseline, boolean localSnapshot) {
        if (closed || pending == null || generation != expected || (!baseline && pending.empty())) return null;
        if (inFlight != null) {
            waitingForLease = true;
            return null;
        }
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
        synchronized (this) {
            if (inFlight != lease) return;
            boolean current = !closed && generation == lease.generation;
            if (current) releaseTiles(lease, applied);
            buffers.release(lease.ticket, current && poolVersion == lease.poolVersion);
            inFlight = null;
            remaining = !closed && (!pending.empty() || waitingForLease);
            waitingForLease = false;
        }
        timings.captureResources(buffers.resources());
        if (remaining && wake != null) wake.run();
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
        buffers.clearIdle();
    }

    synchronized void close() {
        closed = true;
        pending = spare = null;
        planner = null;
        buffers.close();
        pendingSince = 0L;
    }
}
