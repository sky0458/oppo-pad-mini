package io.github.externalvnc.repo.manager.rfb;

import io.github.externalvnc.common.PixelCopyStats.Resources;

/** Accounts for canonical storage and one capture ticket, including storage reserved before allocation. */
final class PixelBufferPool {
    private static final long MAX_IDLE_FULL_BYTES = 48L * 1024 * 1024;
    private static final long MAX_IDLE_PATCH_BYTES = 12L * 1024 * 1024;

    private final long limit, fullRetention, patchRetention;
    private int[] full, patch;
    private Ticket active;
    private long canonical, nextCanonical, retiredCanonical;

    static final class Ticket {
        final int capacity;
        final boolean complete;
        final int[] reused;
        int[] array;
        boolean retired;

        Ticket(int capacity, boolean complete, int[] reused) {
            this.capacity = capacity;
            this.complete = complete;
            this.reused = reused;
            array = reused;
        }

        long bytes() { return (long) capacity * Integer.BYTES; }
    }

    PixelBufferPool(long heapBytes) {
        limit = heapBytes / 8 * 5;
        fullRetention = Math.min(MAX_IDLE_FULL_BYTES, heapBytes / 6);
        patchRetention = Math.min(MAX_IDLE_PATCH_BYTES, heapBytes / 16);
    }

    /** Called on the Reader before a new canonical surface is allocated. */
    synchronized boolean reserveGeometry(long bytes) {
        if (bytes > limit / 2) return false; // Leave room for a mandatory matching capture.
        if (!fits(bytes)) clearIdle();
        if (!fits(bytes)) return false;
        nextCanonical = bytes;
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
        if (active != null) return null;
        int[] reused = reusable(pixels, complete);
        if (reused != null) {
            active = new Ticket(reused.length, complete, reused);
            return active;
        }
        int capacity = complete ? pixels : rounded(pixels);
        if (!fits((long) capacity * Integer.BYTES)) clearIdle();
        if (!fits((long) capacity * Integer.BYTES)) capacity = pixels;
        if (!fits((long) capacity * Integer.BYTES)) return null;
        active = new Ticket(capacity, complete, null);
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
        active = null;
        if (!retain || ticket.retired || ticket.array == null) return;
        if (ticket.complete) {
            if (ticket.bytes() <= fullRetention) full = ticket.array;
        } else if (ticket.bytes() <= patchRetention) {
            patch = ticket.array;
        }
    }

    synchronized void clearIdle() { full = patch = null; }

    synchronized void close() {
        clearIdle();
        retiredCanonical += canonical;
        canonical = nextCanonical = 0;
        if (active != null) active.retired = true;
    }

    synchronized Resources resources() {
        long reserved = nextCanonical, leased = 0, retired = retiredCanonical;
        if (active != null) {
            if (active.retired) retired += active.bytes();
            else if (active.array == null) reserved += active.bytes();
            else leased = active.bytes();
        }
        return new Resources(canonical, idleBytes(), leased, reserved, retired, limit);
    }

    private boolean fits(long additional) {
        return canonical + retiredCanonical + nextCanonical + idleBytes()
                + (active == null ? 0 : active.bytes()) + additional <= limit;
    }

    private long idleBytes() { return bytes(full) + bytes(patch); }

    private static long bytes(int[] array) { return array == null ? 0 : (long) array.length * Integer.BYTES; }
}
