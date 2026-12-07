package io.github.externalvnc.repo.manager.rfb;

import io.github.externalvnc.common.FrameCapture;
import io.github.externalvnc.common.BusinessException;
import io.github.externalvnc.common.FrameMetadata;
import io.github.externalvnc.common.FrameRegion;
import io.github.externalvnc.common.PixelCopyStats.Cause;
import io.github.externalvnc.common.SessionMetrics;
import io.github.externalvnc.repo.manager.rfb.codec.DecodeResult;
import java.io.InterruptedIOException;
import java.util.ArrayList;
import java.util.List;

/** Tracks changes before taking pixel copies. The framebuffer lock protects every copy. */
final class FramebufferDamage {
    enum Merge { COVERED, GREW, RETIRED }

    private final PixelBufferPool buffers;
    private final PixelResourceHandoff handoff;
    private DamageTiles pending, spare;
    private PatchPlanner planner;
    private long generation, poolVersion, pendingSince;
    private int width, height;
    private Lease inFlight;
    private volatile boolean closed;
    private boolean readerStopped, waitingForLease;

    static final class Lease {
        final long generation, poolVersion;
        final int width, height;
        long since;
        final DamageTiles tiles;
        final PatchPlanner planner;
        PixelBufferPool.Ticket ticket;
        List<FrameRegion> regions;
        DamageTiles.Rect growth;

        Lease(long generation, long poolVersion, long since, DamageTiles tiles, PatchPlanner planner, int width, int height) {
            this.generation = generation;
            this.poolVersion = poolVersion;
            this.since = since;
            this.tiles = tiles;
            this.planner = planner;
            this.width = width;
            this.height = height;
        }

        boolean fits(int pixels, boolean full) {
            return ticket != null && ticket.complete == full && ticket.capacity >= pixels;
        }

        // Plan and region descriptors belong to this lease, not to the pending damage map.
        PatchPlanner.Plan plan(Cause full, SessionMetrics.FrameTimings timings) {
            long started = System.nanoTime();
            var plan = full == null ? planner.plan(tiles, tiles.pixels())
                    : new PatchPlanner.Plan(full, width * height, List.of());
            timings.planPixels(System.nanoTime() - started, plan.candidates(), plan.rectangles().size());
            return plan;
        }

        List<FrameRegion> prepareRegions(PatchPlanner.Plan plan) {
            var prepared = new ArrayList<FrameRegion>(plan.rectangles().size());
            int offset = 0;
            for (var rect : plan.rectangles()) {
                prepared.add(new FrameRegion(rect.x(), rect.y(), rect.width(), rect.height(),
                        ticket.array, offset, rect.width()));
                offset += rect.pixels();
            }
            return List.copyOf(prepared);
        }

        /** Only extends a prepared partial ticket; the owner has validated this lease under its monitor. */
        PatchPlanner.Plan extendPrepared(PatchPlanner.Plan original, SessionMetrics.FrameTimings timings) {
            if (ticket == null || ticket.complete) return null;
            long started = System.nanoTime();
            var extended = PatchPlanner.extend(original, growth, ticket.capacity);
            if (extended == null) return null;
            regions = prepareRegions(extended);
            timings.planPixels(System.nanoTime() - started, extended.candidates(), extended.rectangles().size());
            return extended;
        }

        void discardPrepared(PixelBufferPool buffers, boolean retain) {
            var previous = ticket;
            regions = null;
            ticket = null;
            buffers.release(previous, retain);
        }

        PatchPlanner.Plan reuseDense(PixelBufferPool buffers, SessionMetrics.FrameTimings timings) {
            long started = System.nanoTime();
            int written = tiles.pixels();
            if (!planner.dense(written)) return null;
            int length = width * height;
            ticket = buffers.reuseFull(length);
            if (ticket == null) return null;
            var plan = planner.densePlan(written);
            timings.planPixels(System.nanoTime() - started, plan.candidates(), 0);
            timings.captureResources(buffers.resources());
            timings.captureBuffer(length, length, true, true);
            return plan;
        }
    }

    FramebufferDamage() { this(Runtime.getRuntime().maxMemory()); }

    FramebufferDamage(long heapBytes) { this(heapBytes, new PixelResourceHandoff()); }

    FramebufferDamage(long heapBytes, PixelResourceHandoff handoff) {
        buffers = new PixelBufferPool(heapBytes);
        this.handoff = handoff;
    }

    record Layout(int width, int height, DamageTiles pending, DamageTiles spare, PatchPlanner planner) {
        Layout(int width, int height) {
            this(width, height, new DamageTiles(width, height), new DamageTiles(width, height), new PatchPlanner(width, height));
        }
    }

    synchronized void reset(long next, Layout layout) {
        if (closed) return;
        generation = next;
        width = layout.width();
        height = layout.height();
        pending = layout.pending();
        spare = layout.spare();
        planner = layout.planner();
        pendingSince = 0;
        poolVersion++;
        buffers.commitGeometry((long) width * height * Integer.BYTES);
    }

    void reserveGeometry(long bytes, SessionMetrics.FrameTimings timings) throws InterruptedIOException {
        handoff.enter(this, () -> closed);
        if (!buffers.reserveGeometry(bytes)) throw new BusinessException(BusinessException.Code.FRAMEBUFFER_MEMORY_LIMIT);
        timings.captureResources(buffers.resources());
    }

    boolean reserveCodecScratch(long bytes, SessionMetrics.FrameTimings timings) {
        boolean admitted = buffers.reserveCodecScratch(bytes);
        timings.captureResources(buffers.resources());
        return admitted;
    }

    void cancelGeometry() { buffers.cancelGeometry(); }

    void readerFinished(SessionMetrics.FrameTimings timings) {
        if (buffers.readerFinished()) timings.captureResources(buffers.resources());
    }

    synchronized void readerStopped(SessionMetrics.FrameTimings timings) {
        buffers.readerStopped();
        timings.captureResources(buffers.resources());
        readerStopped = true;
        releaseHandoff();
    }

    synchronized void mark(DecodeResult result, long now) {
        if (closed || pending == null || !result.updatesPixels()) return;
        pending.mark(result);
        if (pendingSince == 0 && !pending.empty()) pendingSince = now;
    }

    synchronized int pendingPixels() { return pending == null ? 0 : pending.pixels(); }

    synchronized long pendingSince() { return pendingSince; }

    // With the framebuffer lock held, dense damage can reuse an already admitted full array.
    synchronized PatchPlanner.Plan prepareDense(Lease lease, SessionMetrics.FrameTimings timings) {
        return current(lease) ? lease.reuseDense(buffers, timings) : null;
    }

    boolean prepare(Lease lease, PatchPlanner.Plan plan, SessionMetrics.FrameTimings timings) {
        if (!current(lease)) return false;
        int pixels = plan.pixels();
        boolean full = plan.cause().full();
        if (full) pixels = lease.width * lease.height;
        if (!lease.fits(pixels, full) && !borrow(lease, pixels, full, timings)) return false;
        lease.regions = full ? null : lease.prepareRegions(plan);
        return true;
    }

    FrameCapture copy(FramebufferState source, FrameMetadata metadata, Lease lease,
                      PatchPlanner.Plan plan, SessionMetrics.FrameTimings timings, Runnable wake) {
        long started = System.nanoTime();
        int copied = plan.pixels();
        int[] full = lease.ticket.complete ? lease.ticket.array : null;
        if (full != null) {
            copied = full.length;
            System.arraycopy(source.pixels(), 0, full, 0, copied);
        } else {
            for (FrameRegion region : lease.regions) {
                source.copyRegion(region.x, region.y, region.width, region.height, region.argb, region.offset);
            }
        }
        int written = lease.tiles == null ? 0 : lease.tiles.pixels();
        timings.capturePixels(plan.cause(), written, plan.pixels(), copied, System.nanoTime() - started);
        return new FrameCapture(metadata, source.width(), source.height(), full, lease.regions,
                applied -> release(lease, applied, timings, wake));
    }

    /** Absorb committed writes and reuse the prepared buffers when their copy patches cover those writes. */
    synchronized Merge mergeCommitted(Lease lease, PatchPlanner.Plan plan) {
        if (!current(lease)) return Merge.RETIRED;
        if (lease.tiles == null || pending.empty()) return Merge.COVERED;
        boolean covered = plan.cause().full() || pending.coveredBy(plan.rectangles());
        lease.growth = covered ? null : pending.bounds(128);
        lease.tiles.merge(pending);
        lease.since = lease.since == 0 ? pendingSince : Math.min(pendingSince, lease.since);
        pending.clear();
        pendingSince = 0;
        return covered ? Merge.COVERED : Merge.GREW;
    }

    /** The accumulator monitor protects current-lease validation and prepared buffer replacement. */
    synchronized PatchPlanner.Plan extendPrepared(Lease lease, PatchPlanner.Plan original,
                                                   SessionMetrics.FrameTimings timings) {
        return current(lease) ? lease.extendPrepared(original, timings) : null;
    }

    synchronized boolean current(Lease lease) { return !closed && inFlight == lease && generation == lease.generation; }

    boolean closed() { return closed; }

    private boolean borrow(Lease lease, int length, boolean full, SessionMetrics.FrameTimings timings) {
        synchronized (this) {
            if (!current(lease)) return false;
            boolean retain = lease.ticket != null && lease.ticket.complete != full && lease.poolVersion == poolVersion;
            lease.discardPrepared(buffers, retain);
            lease.ticket = buffers.reserve(length, full);
        }
        timings.captureResources(buffers.resources());
        if (lease.ticket == null) return false;
        var ticket = lease.ticket;
        try {
            if (!ticket.reused) buffers.materialized(ticket, new int[ticket.capacity]);
        } catch (OutOfMemoryError exhausted) {
            throw new BusinessException(BusinessException.Code.FRAMEBUFFER_MEMORY_LIMIT, exhausted);
        }
        timings.captureBuffer(ticket.capacity, length, full, ticket.reused);
        return true;
    }

    synchronized Lease reserve(long expected, boolean baseline, boolean localSnapshot) {
        if (closed || pending == null || generation != expected || (!baseline && pending.empty())) return null;
        if (inFlight != null) {
            waitingForLease = true;
            return null;
        }
        Lease lease = new Lease(generation, poolVersion, pendingSince,
                localSnapshot ? null : pending, planner, width, height);
        if (!localSnapshot) {
            pending = spare;
            spare = null;
            pendingSince = 0L;
        }
        inFlight = lease;
        return lease;
    }

    void release(Lease lease, boolean applied, SessionMetrics.FrameTimings timings, Runnable wake) {
        boolean remaining;
        synchronized (this) {
            if (inFlight != lease) return;
            // A failed apply restores its damage. Only newer work or an existing waiter wakes the output.
            remaining = !closed && (!pending.empty() || waitingForLease);
            boolean current = !closed && generation == lease.generation;
            if (current) releaseTiles(lease, applied);
            lease.discardPrepared(buffers, current && poolVersion == lease.poolVersion);
            inFlight = null;
            waitingForLease = false;
            releaseHandoff();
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

    synchronized void close(SessionMetrics.FrameTimings timings) {
        if (closed) return;
        closed = true;
        pending = spare = null;
        planner = null;
        buffers.close();
        timings.captureResources(buffers.resources());
        pendingSince = 0L;
        handoff.cancelled();
        releaseHandoff();
    }

    private void releaseHandoff() {
        if (closed && readerStopped && inFlight == null) handoff.release(this);
    }
}
