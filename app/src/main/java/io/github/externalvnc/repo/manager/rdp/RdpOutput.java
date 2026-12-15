package io.github.externalvnc.repo.manager.rdp;

import io.github.externalvnc.common.BusinessException;
import io.github.externalvnc.common.BusinessException.Code;
import io.github.externalvnc.common.DesktopEvents;
import io.github.externalvnc.common.FrameDelivery;
import io.github.externalvnc.common.FramePipelineProgress;
import io.github.externalvnc.common.OperationIdentity.SessionIdentity;
import java.nio.ByteBuffer;

/** Owns RDP output geometry and the bounded publication store, independently of socket lifetime. */
final class RdpOutput {
    @FunctionalInterface
    interface InputGeometry { void reset(int width, int height); }

    interface Source {
        long describe(long handle, int[] dimensions);
        long snapshot(long handle, ByteBuffer pixels, int width, int height);
    }

    static final Source NATIVE = new Source() {
        @Override public long describe(long handle, int[] dimensions) {
            return RdpNativeBridge.nativeDescribe(handle, dimensions);
        }

        @Override public long snapshot(long handle, ByteBuffer pixels, int width, int height) {
            return RdpNativeBridge.nativeSnapshot(handle, pixels, width, height);
        }
    };

    private record Geometry(long generation, int width, int height) { }

    private final Object inputLock;
    private final DesktopEvents sink;
    private final SessionIdentity identity;
    private final FramePipelineProgress pipeline;
    private final InputGeometry inputGeometry;
    private final Runnable admittedBaseline;
    private final Source source;
    private final RdpFrames frames = new RdpFrames();
    // Native dimensions scratch is protocol-thread only.
    private final int[] size = new int[2];
    private volatile boolean ready;
    private volatile Geometry geometry = new Geometry(1, RdpFrames.MAX_WIDTH, RdpFrames.MAX_HEIGHT);

    RdpOutput(Object inputLock, DesktopEvents sink, SessionIdentity identity, FramePipelineProgress pipeline,
              InputGeometry inputGeometry, Runnable admittedBaseline, Source source) {
        this.inputLock = inputLock;
        this.sink = sink;
        this.identity = identity;
        this.pipeline = pipeline;
        this.inputGeometry = inputGeometry;
        this.admittedBaseline = admittedBaseline;
        this.source = source;
    }

    long generation() { return geometry.generation(); }
    int width() { return geometry.width(); }
    int height() { return geometry.height(); }
    boolean ready() { return ready; }

    void close() {
        ready = false;
        frames.close();
    }

    void publish(long handle) {
        long sequence = source.describe(handle, size);
        if (sequence <= 0) return;
        Geometry current = updateGeometry(size[0], size[1]);
        long now = pipeline.nowNs();
        var meta = frames.publish(identity, current.generation(), current.width(), current.height(), sequence, now,
                (pixels, w, h) -> source.snapshot(handle, pixels, w, h));
        if (meta == null) {
            ready = frames.hasFrame(current.generation());
            return;
        }
        ready = true;
        admittedBaseline.run();
        pipeline.recordValidPixelDecoded(now, false, false);
        pipeline.recordNativeFrameCommitted(meta, sequence);
        pipeline.recordObservedEncoding("RDP_GDI");
        sink.onFrameAvailable(current.generation(), sequence == 1);
    }

    private Geometry updateGeometry(int width, int height) {
        if (!RdpFrames.fits(width, height)) throw new BusinessException(Code.FRAMEBUFFER_MEMORY_LIMIT);
        // Input cancellation, projection reset and publication share the
        // transport monitor; the potentially large native copy does not.
        synchronized (inputLock) {
            Geometry previous = geometry;
            if (previous.width() == width && previous.height() == height) return previous;
            Geometry now = new Geometry(previous.generation() + 1, width, height);
            inputGeometry.reset(width, height); // Allows releases belonging to the previous trusted scope.
            ready = false;
            geometry = now;
            sink.onFrameGeneration(now.generation());
            sink.onFramebufferGeometryChanged(width, height, null);
            return now;
        }
    }

    FrameDelivery capture(SessionIdentity session, long generation, long revision, boolean baseline) {
        return identity.equals(session) ? frames.acquire(session, generation, revision, baseline) : null;
    }

    boolean replay() {
        if (!ready) return false;
        sink.onFrameAvailable(generation(), true);
        return true;
    }

    void pointerMoved(int x, int y) {
        Geometry at = geometry;
        sink.onPointerMoved(x, y, at.width(), at.height());
    }
}
