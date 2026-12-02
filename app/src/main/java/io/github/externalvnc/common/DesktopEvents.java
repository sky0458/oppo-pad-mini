package io.github.externalvnc.common;

import java.util.List;

public interface DesktopEvents {
    default SessionMetrics metrics() { return null; }
    default void onTcpConnected(EndpointFamily family) { }
    void onConnected(String desktopName, int width, int height);
    /** Frame pixels are reused by the reader thread; copy before asynchronous processing. */
    void onFrame(int width, int height, int[] pixels);
    /** Opt in to immutable dirty rectangles instead of copying every full desktop frame. */
    default boolean usesFrameRegions() { return false; }
    /** currentPixels is reader-owned, usable synchronously to seed or recover the render queue. */
    default void onFrameRegions(int width, int height, List<FrameRegion> regions,
                                int[] currentPixels) { }
    /** Called locally before sending the mouse packet, so the cursor remains responsive. */
    default void onPointerMoved(int x, int y, int width, int height) { }
    default void onResizeCapabilityChanged(boolean supported) { }
    /** Called whenever a server reports physical/virtual remote display geometry. */
    default void onRemoteDisplaysChanged(List<RemoteDisplay> screens, boolean canSwitch) { }
    /** Network wait and framebuffer read/decode time, in milliseconds. */
    default void onFrameTiming(long serverWaitMs, long readDecodeMs, int updateRects) { }
    default void onFrameRefreshState(FrameRefreshState state) { }
    void onError(BusinessException error);
    void onDisconnected();
    void onDiagnostic(LogLevel level, String message);
}
