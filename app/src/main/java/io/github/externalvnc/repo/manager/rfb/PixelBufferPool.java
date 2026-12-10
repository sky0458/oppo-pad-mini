package io.github.externalvnc.repo.manager.rfb;

import io.github.externalvnc.common.PixelCopyStats.Resources;

/** Accounts for canonical storage and one capture ticket, including storage reserved before allocation. */
final class PixelBufferPool {
    private static final long MAX_IDLE_BUFFER_BYTES = 48L * 1024 * 1024;

    private final long limit, idleRetention;
    private int[] full, patch;
    private Ticket active;
    private long canonical, nextCanonical, retiredCanonical, codecScratch;
    private boolean closed;

    static final class Ticket {
        final int capacity;
        final boolean complete;
        final boolean reused;
        int[] array;
        boolean retired;

        Ticket(int capacity, boolean complete, int[] reused) {
            this.capacity = capacity;
            this.complete = complete;
            this.reused = reused != null;
            array = reused;
        }

        long bytes() { return (long) capacity * Integer.BYTES; }
    }

    PixelBufferPool(long heapBytes) {
        limit = heapBytes / 8 * 5;
        idleRetention = Math.min(MAX_IDLE_BUFFER_BYTES, heapBytes / 6);
    }

    /** Called on the Reader before a new canonical surface is allocated. */
    synchronized boolean reserveGeometry(long bytes) {
        if (closed || bytes > (limit - codecScratch) / 2) return false; // Leave room for a mandatory matching capture.
        if (!fits(bytes)) clearIdle();
        if (!fits(bytes)) return false;
        nextCanonical = bytes;
        return true;
    }

    /** Reserve the maximum Native codec allocation before any of it is materialized. */
    synchronized boolean reserveCodecScratch(long bytes) {
        if (closed || bytes <= 0 || codecScratch != 0 || bytes > limit - 2 * canonical) return false;
        if (!fits(bytes)) clearIdle();
        if (!fits(bytes)) return false;
        codecScratch = bytes;
        return true;
    }

    synchronized void cancelGeometry() { nextCanonical = 0; }

    synchronized void commitGeometry(long bytes) {
        retiredCanonical += canonical;
        canonical = bytes;
        nextCanonical = 0;
        if (active != null) active.retired = true;
        clearIdle();
    }

    synchronized boolean readerFinished() {
        long retired = retiredCanonical;
        retiredCanonical = 0;
        return retired != 0;
    }

    synchronized Ticket reserve(int pixels, boolean complete) {
        if (closed || active != null) return null;
        int[] reused = reusable(pixels, complete);
        if (reused != null) {
            active = new Ticket(reused.length, complete, reused);
            return active;
        }
        return reserveNew(pixels, complete);
    }

    private Ticket reserveNew(int pixels, boolean complete) {
        int capacity = complete ? pixels : rounded(pixels);
        if ((long) capacity * Integer.BYTES > idleRetention && (long) pixels * Integer.BYTES <= idleRetention)
            capacity = pixels;
        if (!fits((long) capacity * Integer.BYTES)) clearIdle();
        if (!fits((long) capacity * Integer.BYTES)) capacity = pixels;
        if (!fits((long) capacity * Integer.BYTES)) return null;
        active = new Ticket(capacity, complete, null);
        return active;
    }

    synchronized Ticket reuseFull(int pixels) {
        if (closed || active != null || full == null || full.length != pixels) return null;
        active = new Ticket(pixels, true, full);
        full = null;
        return active;
    }

    private int[] reusable(int pixels, boolean complete) {
        if (complete) {
            int[] result = full;
            full = null;
            return result != null && result.length == pixels ? result : null;
        }
        if (patch == null || patch.length < pixels) return null;
        int[] result = patch;
        patch = null;
        return result;
    }

    private static int rounded(int pixels) {
        int quantum = Math.max(64, Integer.highestOneBit(pixels) >>> 3);
        return (pixels + quantum - 1) & -quantum;
    }

    synchronized void materialized(Ticket ticket, int[] array) {
        if (ticket != active || array.length != ticket.capacity) throw new IllegalStateException("Invalid pixel ticket");
        ticket.array = array;
    }

    synchronized void release(Ticket ticket, boolean retain) {
        if (active != ticket || ticket == null) return;
        int[] array = ticket.array;
        ticket.array = null;
        active = null;
        if (!retain || ticket.retired || array == null || ticket.bytes() > idleRetention) return;
        if (ticket.complete) full = array;
        else patch = array;
    }

    synchronized void clearIdle() { full = patch = null; }

    synchronized void close() {
        if (closed) return;
        closed = true;
        clearIdle();
        if (active != null) active.retired = true;
    }

    synchronized void readerStopped() { canonical = nextCanonical = retiredCanonical = codecScratch = 0; }

    synchronized Resources resources() {
        long reserved = nextCanonical + codecScratch, leased = 0, retired = retiredCanonical;
        if (active != null) {
            if (active.retired) retired += active.bytes();
            else if (active.array == null) reserved += active.bytes();
            else leased = active.bytes();
        }
        return new Resources(closed ? 0 : canonical, idleBytes(), leased, reserved,
                retired + (closed ? canonical : 0), limit);
    }

    private boolean fits(long additional) {
        return canonical + retiredCanonical + nextCanonical + codecScratch + idleBytes()
                + (active == null ? 0 : active.bytes()) + additional <= limit;
    }

    private long idleBytes() { return bytes(full) + bytes(patch); }

    private static long bytes(int[] array) { return array == null ? 0 : (long) array.length * Integer.BYTES; }
}
