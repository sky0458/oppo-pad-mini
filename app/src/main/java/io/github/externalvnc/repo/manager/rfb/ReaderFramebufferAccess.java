package io.github.externalvnc.repo.manager.rfb;

import io.github.externalvnc.common.FramePipelineProgress;
import io.github.externalvnc.common.SessionMetrics;
import io.github.externalvnc.repo.manager.rfb.codec.DecodeContext;
import java.io.IOException;

/** Reader-only transaction. A framed payload may wait on the wire while the pixel lock is released. */
final class ReaderFramebufferAccess implements DecodeContext.ReadGate {
    private final FramebufferState framebuffer;
    private final SessionMetrics.FrameTimings timings;
    private final FramePipelineProgress pipeline;
    private long waitNs, lockedAt;

    ReaderFramebufferAccess(FramebufferState framebuffer, SessionMetrics metrics, FramePipelineProgress pipeline) {
        this.framebuffer = framebuffer;
        this.timings = metrics.timings();
        this.pipeline = pipeline;
    }

    void begin() {
        acquire();
    }

    void rectangle(int index) {
        // Only the first rectangle's framed read can still expose the previous committed image.
        if (index > 0) framebuffer.reserveUncommittedPixels();
    }

    void end(boolean parsed) {
        if (!parsed && !framebuffer.isTainted()) {
            framebuffer.markTainted();
            pipeline.recordFramebufferTainted();
        }
        framebuffer.clearUncommittedPixels();
        release();
    }

    @Override public <T> T read(DecodeContext.PayloadRead<T> packet) throws IOException {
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
