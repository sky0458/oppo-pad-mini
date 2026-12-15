package io.github.externalvnc.repo.manager.rdp;

import io.github.externalvnc.common.FrameDelivery;
import io.github.externalvnc.common.FrameMetadata;
import io.github.externalvnc.common.OperationIdentity.SessionIdentity;
import java.nio.ByteBuffer;

/** Two bounded RGBA slots: newest decoded snapshot and an immutable borrowed display lease. */
final class RdpFrames {
    static final int MAX_WIDTH = 1920, MAX_HEIGHT = 1080;
    private static final int SLOT_BYTES = MAX_WIDTH * MAX_HEIGHT * 4;
    @FunctionalInterface interface Copy { long into(ByteBuffer pixels, int width, int height); }

    private static final class Slot {
        final ByteBuffer pixels = ByteBuffer.allocateDirect(SLOT_BYTES);
        FrameMetadata meta;
        int width, height;
    }

    private Slot first, second, latest;
    private Lease active;
    private long acknowledgedRevision, acknowledgedSequence;
    private boolean closed;

    static boolean fits(int width, int height) {
        return width > 0 && width <= MAX_WIDTH && height > 0 && height <= MAX_HEIGHT;
    }

    synchronized FrameMetadata publish(SessionIdentity session, long generation, int width, int height,
                                       long offered, long now, Copy copy) {
        if (closed || offered <= 0 || !fits(width, height)) return null;
        if (latest != null && latest.meta.frameGeneration() == generation && offered <= latest.meta.frameSequence()) return null;
        Slot slot = writable();
        long sequence = copy.into(slot.pixels, width, height);
        if (sequence != offered) {
            // A failed synchronous copy may have touched the writable slot:
            // never offer it again as proof of an older decoded desktop.
            if (slot == latest) latest = null;
            return null;
        }
        slot.meta = FrameMetadata.trusted(session.transportEpoch(), generation, sequence, now, now, true, false, true, 0);
        slot.width = width;
        slot.height = height;
        latest = slot;
        return slot.meta;
    }

    private Slot writable() {
        if (first == null) first = new Slot();
        if (active == null || active.slot != first) return first;
        if (second == null) second = new Slot();
        return second;
    }

    synchronized FrameDelivery acquire(SessionIdentity session, long generation, long revision, boolean required) {
        if (closed || active != null || latest == null || latest.meta.frameGeneration() != generation
                || latest.meta.transportEpoch() != session.transportEpoch() || revision <= 0) return null;
        if (!required && revision == acknowledgedRevision && latest.meta.frameSequence() <= acknowledgedSequence) return null;
        active = new Lease(latest, revision);
        return active;
    }

    synchronized boolean hasFrame(long generation) {
        return !closed && latest != null && latest.meta.frameGeneration() == generation;
    }

    synchronized void close() {
        closed = true;
        latest = first = second = null;
        // A renderer already in flight retains its one immutable slot until ACK/release.
    }

    private synchronized boolean finish(Lease lease, boolean applied) {
        if (active != lease) return false;
        active = null;
        if (closed || !applied) return false;
        acknowledgedRevision = lease.revision;
        acknowledgedSequence = lease.meta.frameSequence();
        return true;
    }

    private static final class Window implements FrameDelivery.SurfaceWindow {
        private long handle;

        Window(long handle) { this.handle = handle; }

        synchronized long post(Slot slot, int x, int y, int width, int height) {
            return handle == 0 ? -1 : RdpNativeBridge.nativePostWindow(handle, slot.pixels, slot.width,
                    slot.height, x, y, width, height);
        }

        @Override public synchronized void close() {
            long release = handle;
            handle = 0;
            if (release != 0) RdpNativeBridge.nativeCloseWindow(release);
        }
    }

    private final class Lease implements FrameDelivery {
        private final Slot slot;
        private final FrameMetadata meta;
        private final int frameWidth, frameHeight;
        private final long revision;
        private boolean finished, postProved;

        Lease(Slot slot, long revision) {
            this.slot = slot;
            meta = slot.meta;
            frameWidth = slot.width;
            frameHeight = slot.height;
            this.revision = revision;
        }

        @Override public FrameMetadata metadata() { return meta; }
        @Override public int width() { return frameWidth; }
        @Override public int height() { return frameHeight; }
        @Override public boolean nativePixels() { return true; }
        @Override public boolean completeBaseline() { return true; }

        @Override public synchronized SurfaceWindow openNativeWindow(Object surface, int width, int height) {
            if (finished) return null;
            long window = RdpNativeBridge.nativeOpenWindow(surface, width, height);
            return window == 0 ? null : new Window(window);
        }

        @Override public synchronized long applyNativeWindow(SurfaceWindow surface, int x, int y, int width, int height) {
            if (finished || !(surface instanceof Window window)) return -1;
            long bytes = window.post(slot, x, y, width, height);
            postProved = bytes > 0;
            return bytes;
        }

        @Override public synchronized boolean finishAcknowledged(boolean applied) {
            if (finished) return false;
            finished = true;
            return RdpFrames.this.finish(this, postProved && applied);
        }

        @Override public void finish(boolean applied) { finishAcknowledged(applied); }
    }
}
