package io.github.externalvnc.common;

import java.nio.ByteBuffer;

/** A bounded output lease. No backend-specific class crosses the common boundary. */
public interface FrameDelivery extends AutoCloseable {
    FrameMetadata metadata();
    int width();
    int height();

    default FrameCapture javaCapture() { return null; }
    default boolean nativePixels() { return false; }
    /** True only after a successful application that changed no displayed pixels. */
    default boolean noVisibleChange() { return false; }
    default boolean completeBaseline() { return javaCapture() != null && javaCapture().pixels() != null; }
    /** Opaque, output-owned reference; never a canonical pixel allocation. */
    interface SurfaceWindow extends AutoCloseable {
        @Override void close();
        default void retire(long waitNs) { close(); }
    }
    /** Route telemetry is advisory and must not own a lease. */
    enum PresentationRoute { WORKER, UI_SPECIAL, UI_ORDINARY, UI_BASELINE_PENDING, UI_OUTPUT_UNBOUND }
    default void recordPresentationRoute(PresentationRoute route) { }
    default void recordWorkerQueue(long nanos) { }
    default SurfaceWindow openNativeWindow(Object surface, int width, int height) { return null; }
    default long applyNativeWindow(SurfaceWindow window, int x, int y, int width, int height) { return -1; }

    /** Source crop in remote pixels; only the system-owned output is writable. */
    default long applyNativeSurface(Object surface, int x, int y, int width, int height) { return -1; }

    /** Host output consumes a writable native-order ARGB buffer; no intermediate Java surface. */
    default long applyNative(ByteBuffer destination, int strideBytes) { return -1; }

    /** Claim an opaque Native capture ID for exclusive GPU presentation.
     * Zero means unsupported or already claimed; never a native pointer. */
    default long claimGpuCapture() { return 0; }
    /** Called only after the renderer's Native version proof succeeds.
     * Native finish still independently checks that proof. */
    default boolean recordGpuAcknowledgement(long capture, long uploadedBytes) { return false; }
    /** A direct draw can change visible pixels with exactly zero bytes uploaded. */
    default boolean recordDirectAcknowledgement(long capture, boolean changed) { return false; }
    default void recordSharedArena(long allocationBytes) { }
    /** Confirmed staging upload bytes, or -1 before GPU proof. See noVisibleChange for visibility. */
    default long gpuUploadedBytes() { return -1; }
    /** Renderer proof before the exact lease ACK. Pixels can change with zero uploaded bytes. */
    default PresentOutcome gpuOutcome() {
        long bytes = gpuUploadedBytes();
        if (bytes < 0) return PresentOutcome.STALE;
        return noVisibleChange() ? PresentOutcome.UNCHANGED : PresentOutcome.draw(bytes);
    }
    enum NativeBacking { HEAP, DIRECT_MAPPED }
    /** Immutable per-geometry backing carried with the exact lease. */
    default RendererRequest rendererRequest() { return RendererRequest.CPU_WINDOW; }
    default NativeBacking nativeBacking() { return NativeBacking.HEAP; }
    /** Advisory renderer timing; consume synchronously, never retain the array. */
    default void recordGpuTiming(long[] timing) { }
    /** Actual Native memory allocation requirements used by this GPU owner. */
    default void recordGpuAllocation(long imageBytes, long stagingBytes, long capacity, long format) { }

    void finish(boolean applied);
    /** Native implementations return the exact applied-token result after retirement. */
    default boolean finishAcknowledged(boolean applied) {
        finish(applied);
        return applied;
    }
    @Override default void close() { finish(false); }

    static FrameDelivery of(FrameCapture capture) {
        return capture == null ? null : new JavaDelivery(capture);
    }

    final class JavaDelivery implements FrameDelivery {
        private final FrameCapture capture;
        private boolean finished;

        JavaDelivery(FrameCapture capture) { this.capture = capture; }

        @Override public FrameMetadata metadata() { return capture.metadata(); }
        @Override public int width() { return capture.width(); }
        @Override public int height() { return capture.height(); }
        @Override public FrameCapture javaCapture() { return capture; }
        @Override public synchronized void finish(boolean applied) {
            if (finished) return;
            finished = true;
            capture.finish(applied);
        }
    }
}
