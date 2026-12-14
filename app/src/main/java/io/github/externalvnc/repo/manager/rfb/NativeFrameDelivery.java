package io.github.externalvnc.repo.manager.rfb;

import io.github.externalvnc.common.FrameDelivery;
import io.github.externalvnc.common.FrameMetadata;
import io.github.externalvnc.common.PresentOutcome;
import io.github.externalvnc.common.RendererRequest;
import io.github.externalvnc.repo.manager.rfb.codec.NativeWireSession;
import io.github.externalvnc.repo.manager.rfb.codec.NativeFrameSession;
import java.nio.ByteBuffer;
import java.util.function.BiConsumer;

/** Exact-once lease owner; the controller never receives canonical Native pointers. */
final class NativeFrameDelivery implements FrameDelivery {
    private NativeWireSession.PublishedLease published;
    private final FrameMetadata metadata;
    private final int width, height;
    private final long output, commitSequence, nativeSequence;
    private final long acquiredAtNs = System.nanoTime();
    private final boolean baseline;
    private final NativeBacking backing;
    private final RendererRequest renderer;
    private BiConsumer<NativeFrameDelivery, Boolean> completed;
    private final NativePlaneMetrics metrics;
    private boolean finished, noVisibleChange;
    private volatile PresentationRoute route;
    private PresentOutcome gpuOutcome = PresentOutcome.STALE;
    private long computeFillNs = -1;
    private NativeGpuMetrics gpuMetrics;

    NativeFrameDelivery(NativeWireSession.PublishedLease published, FrameMetadata metadata,
                        int width, int height, long output, long commitSequence, boolean baseline,
                        BiConsumer<NativeFrameDelivery, Boolean> completed,
                        NativePlaneMetrics metrics, NativeBacking backing, RendererRequest renderer) {
        this.published = published;
        this.metadata = metadata;
        this.width = width;
        this.height = height;
        this.output = output;
        this.commitSequence = commitSequence;
        this.nativeSequence = published.lease().sequence();
        this.baseline = baseline;
        this.backing = backing;
        this.renderer = renderer;
        this.completed = completed;
        this.metrics = metrics;
    }

    @Override public FrameMetadata metadata() { return metadata; }
    @Override public int width() { return width; }
    @Override public int height() { return height; }
    @Override public boolean nativePixels() { return true; }
    @Override public RendererRequest rendererRequest() { return renderer; }
    @Override public NativeBacking nativeBacking() { return backing; }
    long output() { return output; }
    long nativeSequence() { return nativeSequence; }

    long commitSequence() { return commitSequence; }
    @Override public boolean completeBaseline() { return baseline; }
    @Override public synchronized boolean noVisibleChange() { return noVisibleChange; }

    @Override public synchronized long applyNative(ByteBuffer destination, int strideBytes) {
        if (finished) return -1;
        long copied = published.lease().apply(destination, strideBytes);
        metrics.delivery(copied);
        return copied;
    }

    private record OutputWindow(NativeFrameSession.Window nativeWindow, NativePlaneMetrics metrics) implements SurfaceWindow {
        @Override public void close() {
            long started = System.nanoTime();
            nativeWindow.close();
            metrics.windowClosed(System.nanoTime() - started);
        }

        @Override public void retire(long waitNs) {
            metrics.targetRetireWait(waitNs);
            close();
        }
    }

    @Override public void recordPresentationRoute(PresentationRoute selected) {
        route = selected;
        metrics.routes.selected(selected);
    }

    @Override public void recordWorkerQueue(long nanos) { metrics.workerQueue(nanos); }

    @Override public synchronized SurfaceWindow openNativeWindow(Object surface, int width, int height) {
        if (finished) return null;
        long started = System.nanoTime();
        var window = NativeFrameSession.Window.open(surface, width, height);
        metrics.windowOpened(window != null, System.nanoTime() - started);
        return window == null ? null : new OutputWindow(window, metrics);
    }

    @Override public synchronized long applyNativeWindow(SurfaceWindow window, int x, int y, int width, int height) {
        if (finished || !(window instanceof OutputWindow outputWindow)) return -1;
        long started = System.nanoTime();
        return recordSurface(published.lease().applyWindow(outputWindow.nativeWindow(), x, y, width, height), started);
    }

    @Override public synchronized long applyNativeSurface(Object surface, int x, int y, int width, int height) {
        if (finished) return -1;
        long started = System.nanoTime();
        return recordSurface(published.lease().applySurface(surface, x, y, width, height), started);
    }

    private long recordSurface(long copied, long started) {
        noVisibleChange = copied == 0;
        long returned = System.nanoTime();
        metrics.surface(copied, published.lease().surfaceBufferBytes(), returned - started);
        if (copied > 0) {
            metrics.postTiming(output, returned, returned - started, returned - acquiredAtNs);
            metrics.surfaceStages(published.lease());
        }
        metrics.delivery(copied);
        return copied;
    }

    @Override public synchronized long claimGpuCapture() {
        if (finished) return 0;
        long capture = published.lease().claimGpuCapture();
        if (capture > 0) gpuMetrics = metrics.gpu();
        return capture;
    }

    @Override public synchronized boolean recordGpuAcknowledgement(long capture, long uploadedBytes) {
        if (uploadedBytes < 0) return false;
        return recordGpuProof(capture, uploadedBytes == 0
                ? PresentOutcome.UNCHANGED : PresentOutcome.draw(uploadedBytes));
    }

    @Override public synchronized boolean recordDirectAcknowledgement(long capture, boolean changed) {
        return recordGpuProof(capture, changed ? PresentOutcome.draw(0) : PresentOutcome.UNCHANGED);
    }

    private boolean recordGpuProof(long capture, PresentOutcome outcome) {
        if (finished || !published.lease().recordGpuAcknowledgement(capture)) return false;
        gpuOutcome = outcome;
        noVisibleChange = !outcome.changed();
        metrics.delivery(outcome.bytes());
        return true;
    }

    @Override public synchronized void recordSharedArena(long allocationBytes) {
        if (!finished && gpuMetrics != null) gpuMetrics.sharedArena(allocationBytes);
    }

    @Override public synchronized PresentOutcome gpuOutcome() { return gpuOutcome; }

    @Override public synchronized long gpuUploadedBytes() { return gpuOutcome.accepted() ? gpuOutcome.bytes() : -1; }

    @Override public synchronized void recordGpuTiming(long[] timing) {
        if (!finished && gpuMetrics != null && gpuOutcome.accepted()) computeFillNs = gpuMetrics.proof(timing);
    }

    @Override public synchronized void recordGpuAllocation(long imageBytes, long stagingBytes, long capacity, long format) {
        if (!finished && gpuMetrics != null) gpuMetrics.allocation(imageBytes, stagingBytes, capacity, format);
    }

    private void finishGpu(boolean acknowledged) {
        long now = System.nanoTime();
        gpuMetrics.finished(acknowledged, gpuUploadedBytes(), now - acquiredAtNs, gpuOutcome.changed());
        if (acknowledged && gpuOutcome.changed())
            gpuMetrics.acceptedChange(now, output, metadata.frameGeneration(), gpuOutcome.bytes(), computeFillNs);
    }

    @Override public void finish(boolean applied) { finishAcknowledged(applied); }

    @Override public synchronized boolean finishAcknowledged(boolean applied) {
        if (finished) return false;
        finished = true;
        var held = published;
        var callback = completed;
        // Retired frame/status objects must not retain a publication owner or native lease.
        published = null;
        completed = null;
        boolean acknowledged = false;
        try {
            acknowledged = held.lease().finish(applied) && applied;
        } finally {
            if (!acknowledged) metrics.routes.failed(route);
            metrics.applied(acknowledged);
            if (gpuMetrics != null) finishGpu(acknowledged);
            callback.accept(this, acknowledged);
        }
        return acknowledged;
    }
}
