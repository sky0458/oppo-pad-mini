package io.github.externalvnc.repo.manager.rfb;

import io.github.externalvnc.common.FramePipelineProgress;
import io.github.externalvnc.common.SessionMetrics;
import io.github.externalvnc.repo.manager.rfb.codec.ard.mvs.ArdMvsDecoder;
import java.io.IOException;

/** Reader-only transaction. A framed payload may wait on the wire while the pixel lock is released. */
final class ReaderFramebufferAccess implements ArdMvsDecoder.ReadGate {
    private final FramebufferState framebuffer;
    private final SessionMetrics.FrameTimings timings;
    private final FramePipelineProgress pipeline;
    private long waitNs, lockedAt;
    // Observed only through the framebuffer while its pixel lock is held.
    private boolean uncommitted, readingUpdate;

    ReaderFramebufferAccess(SessionMetrics metrics, FramePipelineProgress pipeline) {
        framebuffer = new FramebufferState(() -> uncommitted);
        this.timings = metrics.timings();
        this.pipeline = pipeline;
    }

    FramebufferState framebuffer() { return framebuffer; }

    void begin() {
        acquire();
        readingUpdate = true;
    }

    void rectangle(int index) {
        // Only the first rectangle's framed read can still expose the previous committed image.
        uncommitted = index > 0;
    }

    void end(boolean parsed) {
        if (!parsed && !framebuffer.isTainted()) {
            framebuffer.markTainted();
            pipeline.recordFramebufferTainted();
        }
        uncommitted = false;
        readingUpdate = false;
        release();
    }

    <T> T prepareResize(ArdMvsDecoder.PayloadRead<T> allocation) throws IOException {
        return readingUpdate ? read(allocation) : allocation.read();
    }

    @Override public <T> T read(ArdMvsDecoder.PayloadRead<T> packet) throws IOException {
        release();
        try {
            return packet.read();
        } finally {
            acquire();
        }
    }

    private void acquire() {
        long start = pipeline.nowNs();
        framebuffer.lock();
        lockedAt = pipeline.nowNs();
        waitNs = lockedAt - start;
    }

    private void release() {
        long heldNs = pipeline.nowNs() - lockedAt;
        framebuffer.unlock();
        timings.recordLock(waitNs, heldNs, true);
    }
}
