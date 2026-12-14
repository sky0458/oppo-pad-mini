package io.github.externalvnc.common;

import java.util.List;

public interface DesktopEvents {
    default SessionMetrics metrics() { return null; }
    default FramePipelineProgress pipelineProgress() { return null; }
    default void onTcpConnected(EndpointFamily family) { }
    void onConnected(String desktopName, int width, int height);
    /** Frame pixels are reused by the reader thread; copy before asynchronous processing. */
    void onFrame(int width, int height, int[] pixels);
    /** Opt in to immutable dirty rectangles instead of copying every full desktop frame. */
    default boolean usesFrameRegions() { return false; }
    /** Deferred delivery exchanges progress notifications for pixel copies at presentation time. */
    default boolean usesFrameCapture() { return false; }
    /** Explicit consumer capability; Android opts in only after safe output integration. */
    default boolean usesNativeFrameDelivery() { return false; }
    /** System-owned Android NativeWindow, not an app-owned direct buffer. */
    default boolean usesNativeSurfaceDelivery() { return false; }
    default RendererRequest rendererRequest() { return RendererRequest.CPU_WINDOW; }
    default void onFrameAvailable(long generation, boolean priority) { }
    /** currentPixels is reader-owned, usable synchronously to seed or recover the render queue. */
    default void onFrameRegions(int width, int height, List<FrameRegion> regions,
                                int[] currentPixels) { }
    /** The reader reports generation invalidation before delivering any new-generation pixels. */
    default void onFrameGeneration(long generation) { }
    default void onValidatedFrame(long generation, long sequence, int width, int height,
                                  List<FrameRegion> regions, int[] currentPixels) {
        if (regions == null) onFrame(width, height, currentPixels);
        else onFrameRegions(width, height, regions, currentPixels);
    }
    /**
     * Delivers a validated frame where {@code pixelsOwned == true} indicates {@code currentPixels}
     * is already an isolated immutable copy that may be adopted directly without cloning (FIX-08).
     */
    default void onValidatedFrame(long generation, long sequence, int width, int height,
                                  List<FrameRegion> regions, int[] currentPixels, boolean pixelsOwned) {
        onValidatedFrame(generation, sequence, width, height, regions, currentPixels);
    }
    /**
     * Delivers a validated frame with explicit trustworthiness, completion, and per-frame decode
     * metadata so trusted complete framebuffers promote immediately to UI baselines while tainted
     * or incomplete framebuffers are strictly rejected (FR-04, FR-05).
     */
    default void onValidatedFrame(FrameMetadata metadata, int width, int height,
                                  List<FrameRegion> regions, int[] currentPixels, boolean pixelsOwned) {
        if (metadata == null || metadata.framebufferTainted()) return;
        onValidatedFrame(metadata.frameGeneration(), metadata.frameSequence(),
                width, height, regions, currentPixels, pixelsOwned);
    }
    default void onNegotiated(AuthMode mode, boolean fastColor, boolean serverPush) { }
    default void onEncodingCapabilities(EncodingCapabilities capabilities) { }
    default void onEncodingCapabilities(long revision, EncodingCapabilities capabilities) {
        onEncodingCapabilities(capabilities);
    }
    default void onEncodingSwitchEvent(EncodingSwitchEvent event) { }
    default void onEncodingSwitchState(long switchToken, long switchGeneration, String state,
                                       boolean effective, boolean serverIgnored, String reason) { }
    default void onApplePushStatusChanged(TrafficControlMode.ApplePushStatus status) { }
    /** Called locally before sending the mouse packet, so the cursor remains responsive. */
    default void onPointerMoved(int x, int y, int width, int height) { }
    default void onResizeCapabilityChanged(boolean supported) { }
    default void onResolutionChanged() { }
    /** Called whenever a server reports physical/virtual remote display geometry. */
    default void onRemoteDisplaysChanged(List<RemoteDisplay> screens, boolean canSwitch) { }
    /** Called when server framebuffer dimensions or Apple active display ID change. */
    default void onFramebufferGeometryChanged(int width, int height, Long activeDisplayId) { }
    /** Identity evidence from Apple's DisplayInfo2 layout, including combined display scope. */
    default void onAppleDisplayLayout(long generation, Long activeDisplayId) { }
    /** Network wait and framebuffer read/decode time, in milliseconds. */
    default void onFrameTiming(long serverWaitMs, long readDecodeMs, int updateRects) { }
    default void onTransportProgress(TransportProgress progress) { }
    default void onDiagnostic(LogLevel level, String category, String message) { onDiagnostic(level, message); }
    default void onInputBacklog() { }
    default void onHealthChanged(ConnectionHealth health) { }
    default void onFrameRefreshState(FrameRefreshState state) { }
    default OperationIdentity.SessionIdentity sessionIdentity() { return null; }
    default void onRecoveryRefreshEvent(RecoveryRefreshEvent event) { }
    default void onRecoveryRefreshSent(RefreshReason reason, long flushedAtNs, boolean appleResubscribed) { }
    default void onRecoveryRefreshSent(long frameGeneration, RefreshReason reason, long flushedAtNs,
                                       boolean appleResubscribed) {
        onRecoveryRefreshSent(reason, flushedAtNs, appleResubscribed);
    }
    default void onRecoveryRefreshTimedOut(RefreshReason reason, long flushedAtNs) { }
    default void onRecoveryRefreshTimedOut(long frameGeneration, RefreshReason reason, long flushedAtNs) {
        onRecoveryRefreshTimedOut(reason, flushedAtNs);
    }
    void onError(BusinessException error);
    default void onTransportClose(TransportClose close) { }
    void onDisconnected();
    void onDiagnostic(LogLevel level, String message);
}
