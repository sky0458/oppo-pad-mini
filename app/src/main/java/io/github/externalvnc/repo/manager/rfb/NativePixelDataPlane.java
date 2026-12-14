package io.github.externalvnc.repo.manager.rfb;

import io.github.externalvnc.common.DesktopEvents;
import io.github.externalvnc.common.FrameDelivery;
import io.github.externalvnc.common.FrameMetadata;
import io.github.externalvnc.common.FramePipelineProgress;
import io.github.externalvnc.common.OperationIdentity;
import io.github.externalvnc.common.SessionMetrics;
import io.github.externalvnc.repo.manager.rfb.codec.DecodeContext;
import io.github.externalvnc.repo.manager.rfb.codec.DecodeResult;
import io.github.externalvnc.repo.manager.rfb.codec.EncodingId;
import io.github.externalvnc.repo.manager.rfb.codec.EncodingRegistry;
import io.github.externalvnc.repo.manager.rfb.codec.NativeWireSession;
import io.github.externalvnc.repo.manager.rfb.codec.RectangleDecoder;
import io.github.externalvnc.repo.manager.rfb.codec.RectangleHeader;
import java.io.DataInputStream;
import java.io.IOException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.function.Consumer;

/** Real Native owner, using the same production RFB decoder registry/validation as Java. */
final class NativePixelDataPlane implements PixelDataPlane {
    private final NativeWireSession wire;
    private final NativeFramePublication publication;
    private final FramebufferState geometry;
    private final FramePipelineProgress pipeline;
    private final DesktopEvents listener;
    private final NativePlaneMetrics nativeMetrics = new NativePlaneMetrics();
    private final NativeMvsTelemetry mvsMetrics;
    private final long epoch;
    private boolean installed;

    NativePixelDataPlane(NativeWireSession wire, FramebufferState geometry, DesktopEvents listener,
                         FramePipelineProgress pipeline, SessionMetrics metrics,
                         PixelResourceHandoff handoff, Object reservation, long epoch, ScheduledExecutorService stripeTimer) {
        this.wire = wire;
        this.epoch = epoch;
        mvsMetrics = new NativeMvsTelemetry(epoch);
        this.geometry = geometry;
        this.listener = listener;
        this.pipeline = pipeline;
        publication = new NativeFramePublication(wire, geometry, listener, pipeline, metrics, handoff,
                reservation, epoch, nativeMetrics, stripeTimer);
    }

    @Override public void register(EncodingRegistry registry, DecodeContext context) {
        register(registry, EncodingId.RAW, EncodingId.COPY_RECT, EncodingId.ZLIB, EncodingId.ZRLE);
        if (context.appleServer()) register(registry, EncodingId.ARD_MVS, EncodingId.ARD_THOUSANDS);
    }

    private void register(EncodingRegistry registry, int... ids) {
        for (int id : ids) registry.register(new NativeRectangle(id, wire, nativeMetrics, mvsMetrics));
    }

    private record NativeRectangle(int encodingId, NativeWireSession wire, NativePlaneMetrics metrics,
                                   NativeMvsTelemetry mvsMetrics) implements RectangleDecoder {
        @Override public DecodeResult decode(DataInputStream in, RectangleHeader header, DecodeContext context)
                throws IOException {
            var result = wire.readRectangle(in, header, id -> id == encodingId).result();
            metrics.rectangle(result);
            mvsMetrics.record(result);
            return result;
        }
    }

    @Override public void begin() throws IOException {
        wire.beginUpdate();
        nativeMetrics.begin();
    }

    @Override public Commit commit(FrameUpdateEvidence.Snapshot evidence, Consumer<FrameMetadata> beforePublish)
            throws IOException {
        return publication.commit(evidence, beforePublish);
    }

    @Override public void end(boolean parsed) {
        if (parsed) return;
        wire.abortUpdate();
        nativeMetrics.aborted();
        geometry.markTainted();
        pipeline.recordFramebufferTainted();
    }

    @Override public long resize(int width, int height) throws IOException {
        FramebufferState.checkedPixels(width, height);
        publication.beginGeometryChange();
        int stride = listener.usesNativeSurfaceDelivery() ? 0 : width * Integer.BYTES;
        boolean resize = installed;
        if (resize) wire.resize(geometry.generation() + 1, width, height, stride);
        var admission = wire.arenaAdmission();
        installed = true;
        FrameDelivery.NativeBacking backing = admission.mappedBytes() > 0
                ? FrameDelivery.NativeBacking.DIRECT_MAPPED : FrameDelivery.NativeBacking.HEAP;
        long generation = publication.installGeometry(width, height, backing);
        if (resize) listener.onDiagnostic(io.github.externalvnc.common.LogLevel.INFO, "CODEC",
                "arenaPhase=GEOMETRY_RESIZE transport=" + epoch + " geometryGeneration=" + generation + " " + admission.fields());
        nativeMetrics.reserved(wire.reservedBytes());
        return generation;
    }

    @Override public boolean requestSnapshot(long generation, OperationIdentity identity) {
        return publication.requestSnapshot(generation, identity);
    }
    @Override public boolean deferred() { return true; }
    @Override public boolean commitDamageKnown() { return true; }
    @Override public io.github.externalvnc.common.FrameCapture capture(long generation, boolean baseline) {
        nativeMetrics.legacyCapture();
        return null;
    }
    @Override public FrameDelivery delivery(long generation, long output, boolean baseline) {
        return publication.acquire(generation, output, baseline);
    }
    @Override public void updateFinished(long generation, boolean first) {
        if (generation > 0) listener.onFrameAvailable(generation, first);
        nativeMetrics.report(listener, geometry, pipeline, epoch, false);
        mvsMetrics.report(listener, wire, geometry.generation(), false);
    }
    /** Called from the cancelling thread; do not wait on the socket reader's monitor. */
    @Override public void close() { publication.close(); }
    @Override public void readerStopped() {
        try {
            mvsMetrics.report(listener, wire, geometry.generation(), true);
        } finally {
            try { wire.close(); }
            finally {
                publication.readerStopped();
                nativeMetrics.report(listener, geometry, pipeline, epoch, true);
            }
        }
    }
}
