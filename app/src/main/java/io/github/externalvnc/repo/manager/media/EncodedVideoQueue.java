package io.github.externalvnc.repo.manager.media;

import java.nio.ByteBuffer;
import java.util.ArrayDeque;

/**
 * Bounded, reference-order ingress from a media transport to its decoder owner.
 * Losing even a compressed delta ends this decoder generation. No per-AU waits,
 * unbounded Handler posting, decoded pixel copies, or latest-wins replacement.
 */
public final class EncodedVideoQueue {
    public static final int MAX_UNITS = 8;
    public static final int MAX_BYTES = 16 * 1024 * 1024;
    private static final long SECOND_NS = 1_000_000_000L;

    public enum Admission { ACCEPTED, WAITING_FOR_SYNC, STALE, RESTART_REQUIRED }

    /** The adapter donates payload bytes; neither producer nor queue mutates them. */
    public record Unit(long decoderGeneration, long frameId, long timestamp, int clockRate,
                       int band, int bands, int submittedMask, boolean frameEnd, boolean sync,
                       boolean discontinuity, long arrivedNs, ByteBuffer payload) {
        public Unit {
            if (payload == null) throw new IllegalArgumentException("Missing access unit storage");
            payload = payload.slice().asReadOnlyBuffer();
        }
        @Override public ByteBuffer payload() { return payload.asReadOnlyBuffer(); }
        public int payloadBytes() { return payload.remaining(); }
    }

    private final ArrayDeque<Unit> units = new ArrayDeque<>(MAX_UNITS);
    private long generation, maxWaitNs;
    private int bytes;
    private boolean active, synced, needsRestart;

    /** The decoder owner changes generation on a rebuild or a new format. */
    public synchronized boolean begin(long nextGeneration, int fps) {
        if (nextGeneration <= generation) return false;
        if (fps < 1 || fps > 60) throw new IllegalArgumentException("Unsupported media rate");
        clear();
        generation = nextGeneration;
        maxWaitNs = (2 * SECOND_NS + fps - 1) / fps;
        active = true;
        synced = needsRestart = false;
        return true;
    }

    public synchronized Admission offer(Unit unit, long nowNs) {
        if (!owns(unit.decoderGeneration())) return Admission.STALE;
        if (needsRestart) return Admission.RESTART_REQUIRED;
        if (breaksContinuity(unit, nowNs)) return invalidate();
        if (!synced && !unit.sync()) return Admission.WAITING_FOR_SYNC;
        int size = unit.payloadBytes();
        if (units.size() == MAX_UNITS || size > MAX_BYTES - bytes) return invalidate();
        units.addLast(unit);
        bytes += size;
        synced = true;
        return Admission.ACCEPTED;
    }

    /** Called by the single decoder owner before putting an AU into a codec input buffer. */
    public synchronized Unit poll(long expectedGeneration, long nowNs) {
        if (!owns(expectedGeneration) || needsRestart) return null;
        if (expiredHead(nowNs)) {
            invalidate();
            return null;
        }
        Unit unit = units.pollFirst();
        if (unit != null) bytes -= unit.payloadBytes();
        return unit;
    }

    public synchronized boolean restartRequired(long expectedGeneration) {
        return owns(expectedGeneration) && needsRestart;
    }

    public synchronized void retire(long expectedGeneration) {
        if (!owns(expectedGeneration)) return;
        active = false;
        clear();
    }

    public synchronized int queuedBytes() { return bytes; }
    public synchronized int queuedUnits() { return units.size(); }

    private boolean owns(long expectedGeneration) { return active && expectedGeneration == generation; }

    private boolean breaksContinuity(Unit unit, long nowNs) {
        // A fresh generation has no prior references to invalidate.
        return (synced && unit.discontinuity()) || !valid(unit) || expiredHead(nowNs) || expired(unit, nowNs);
    }

    private static boolean valid(Unit unit) {
        return unit.payloadBytes() > 0 && unit.payloadBytes() <= MAX_BYTES && unit.frameId() > 0
                && unit.clockRate() > 0 && validBands(unit);
    }

    private static boolean validBands(Unit unit) {
        int bands = unit.bands(), band = unit.band();
        if ((bands != 1 && bands != 4) || band < 0 || band >= bands) return false;
        int full = (1 << bands) - 1, mask = unit.submittedMask();
        return (mask & ~full) == 0 && (mask & (1 << band)) != 0;
    }

    private boolean expiredHead(long nowNs) {
        Unit head = units.peekFirst();
        return head != null && expired(head, nowNs);
    }

    private boolean expired(Unit unit, long nowNs) {
        long age = nowNs - unit.arrivedNs();
        return age < 0 || age > maxWaitNs;
    }

    private Admission invalidate() {
        clear();
        needsRestart = true;
        return Admission.RESTART_REQUIRED;
    }

    private void clear() {
        units.clear();
        bytes = 0;
    }
}
