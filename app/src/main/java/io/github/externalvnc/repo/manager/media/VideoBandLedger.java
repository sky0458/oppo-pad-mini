package io.github.externalvnc.repo.manager.media;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Metadata only, confined to one decoder/compositor owner. A complete snapshot
 * means its decoded outputs are ready, not that the GPU or display used them.
 */
public final class VideoBandLedger {
    public static final int MAX_PENDING_FRAMES = 2;
    public static final int MAX_OUTSTANDING_TICKETS = 8;

    public enum Admission { ACCEPTED, STALE, INVALID, FULL }

    public record Submission(Admission admission, long ticketId) { }

    public record Snapshot(long epoch, long frameId, List<Long> bandTickets) {
        public Snapshot {
            bandTickets = List.copyOf(bandTickets);
        }
    }

    private final ArrayDeque<Frame> pending = new ArrayDeque<>(MAX_PENDING_FRAMES);
    private final Map<Long, Frame> outstanding = new HashMap<>(MAX_OUTSTANDING_TICKETS);
    private long epoch;
    private long nextTicket;
    private long lastFrame;
    private int bands;
    private boolean lastEnded;
    private Snapshot baseline;

    /**
     * Invalidate prior metadata only. The owner must retire prior GPU/codec
     * leases separately; neither reset nor a stale callback releases a buffer.
     */
    public boolean reset(long nextEpoch, int bandCount) {
        if (nextEpoch <= epoch) return false;
        if (bandCount != 1 && bandCount != 4) throw new IllegalArgumentException("Invalid band count");
        pending.clear();
        outstanding.clear();
        baseline = null;
        epoch = nextEpoch;
        bands = bandCount;
        lastFrame = nextTicket = 0;
        lastEnded = true;
        return true;
    }

    /**
     * Register a submission before handing it to the decoder. FULL changes
     * nothing; retry in order after draining, or restart the decoder generation.
     * INVALID never permits the owner to skip the unit and continue decoding.
     */
    public Submission submit(long callbackEpoch, long frameId, int band,
                             int changedMask, boolean endOfFrame) {
        if (!owns(callbackEpoch)) return rejected(Admission.STALE);
        if (!validCoordinates(frameId, band)) return rejected(Admission.INVALID);
        if (frameId == lastFrame) return appendBand(band, changedMask, endOfFrame);
        return startFrame(frameId, band, changedMask, endOfFrame);
    }

    private Submission startFrame(long frameId, int band, int mask, boolean endOfFrame) {
        if (!canStart(frameId) || mask != (1 << band)) return rejected(Admission.INVALID);
        if (pending.size() == MAX_PENDING_FRAMES || ticketsFull()) return rejected(Admission.FULL);
        var frame = new Frame(frameId, bands);
        pending.addLast(frame);
        lastFrame = frameId;
        return register(frame, band, mask, endOfFrame);
    }

    private Submission appendBand(int band, int mask, boolean endOfFrame) {
        Frame frame = pending.peekLast();
        if (lastEnded || frame == null || mask != (frame.mask | (1 << band)))
            return rejected(Admission.INVALID);
        if (ticketsFull()) return rejected(Admission.FULL);
        return register(frame, band, mask, endOfFrame);
    }

    private Submission register(Frame frame, int band, int mask, boolean endOfFrame) {
        long ticket = ++nextTicket;
        frame.latest[band] = ticket;
        frame.mask = mask;
        frame.ended = lastEnded = endOfFrame;
        frame.remaining++;
        outstanding.put(ticket, frame);
        return new Submission(Admission.ACCEPTED, ticket);
    }

    private boolean validCoordinates(long frameId, int band) {
        return frameId > 0 && band >= 0 && band < bands && nextTicket < Long.MAX_VALUE;
    }

    private boolean ticketsFull() { return outstanding.size() == MAX_OUTSTANDING_TICKETS; }

    private boolean canStart(long frameId) {
        return lastEnded && (lastFrame == 0
                || (lastFrame < Long.MAX_VALUE && frameId == lastFrame + 1));
    }

    /** Mark the exact ticket ready after its decoder output is safely usable. */
    public boolean complete(long callbackEpoch, long ticketId) {
        if (!owns(callbackEpoch)) return false;
        Frame frame = outstanding.remove(ticketId);
        if (frame == null) return false;
        frame.remaining--;
        return true;
    }

    /**
     * FIFO; all tickets, including superseded ones, must be complete.
     * A partial initial picture is drained without becoming a baseline.
     */
    public Snapshot pollReady(long callbackEpoch) {
        if (!owns(callbackEpoch)) return null;
        Frame frame = pending.peekFirst();
        while (frame != null && frame.ended && frame.remaining == 0) {
            pending.removeFirst();
            if (baseline != null || frame.mask == (1 << bands) - 1) {
                List<Long> merged = new ArrayList<>(bands);
                for (int band = 0; band < bands; band++) {
                    long ticket = frame.latest[band];
                    merged.add(ticket != 0 ? Long.valueOf(ticket) : baseline.bandTickets().get(band));
                }
                baseline = new Snapshot(epoch, frame.id, merged);
                return baseline;
            }
            frame = pending.peekFirst();
        }
        return null;
    }

    /**
     * Whether the metadata may still require this ticket. False is NOT a
     * release fence: any compositor consumer must also prove GPU retirement.
     */
    public boolean retains(long callbackEpoch, long ticketId) {
        if (!owns(callbackEpoch) || ticketId <= 0) return false;
        if (outstanding.containsKey(ticketId)) return true;
        for (Frame frame : pending) {
            for (long latest : frame.latest) {
                if (latest == ticketId) return true;
            }
        }
        return baseline != null && baseline.bandTickets().contains(ticketId);
    }

    private boolean owns(long callbackEpoch) {
        return epoch != 0 && callbackEpoch == epoch;
    }

    private static Submission rejected(Admission admission) {
        return new Submission(admission, 0);
    }

    private static final class Frame {
        private final long id;
        private final long[] latest;
        private int mask;
        private int remaining;
        private boolean ended;

        Frame(long id, int bands) {
            this.id = id;
            latest = new long[bands];
        }
    }
}
