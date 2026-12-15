package io.github.externalvnc.repo;

import io.github.externalvnc.common.TrackpadPinchAction;
import io.github.externalvnc.common.TrackpadSwipe;

import java.util.List;
import io.github.externalvnc.common.AuthMode;
import io.github.externalvnc.common.ConnectionProfile;
import io.github.externalvnc.common.DesktopEvents;
import io.github.externalvnc.common.EncodingMode;
import io.github.externalvnc.common.FrameCapture;
import io.github.externalvnc.common.FrameDelivery;
import io.github.externalvnc.common.RemoteDisplay;
import io.github.externalvnc.common.RemoteResolution;
import io.github.externalvnc.common.ResolutionEvidence;
import io.github.externalvnc.common.RefreshReason;
import io.github.externalvnc.common.TrafficExperiment;
import io.github.externalvnc.common.OperationIdentity;
import io.github.externalvnc.common.InputResult;

/** One authenticated remote desktop transport. Input submissions are ordered and nonblocking. */
public interface RemoteConnection extends AutoCloseable {
    interface Factory {
        RemoteConnection create(ConnectionProfile profile, String username, String password,
                                AuthMode mode, DesktopEvents events);
    }

    void runBlocking();
    void setFastColor(boolean enabled);
    default void setEncodingMode(EncodingMode mode) { }
    void setTargetFps(int fps);
    int getFramebufferWidth();
    int getFramebufferHeight();
    int getInteractionWidth();
    int getInteractionHeight();
    List<RemoteDisplay> getRemoteDisplays();
    boolean supportsDisplaySwitch();
    boolean supportsRemoteResize();
    boolean selectAppleDisplay(Long id);
    default boolean submitDisplaySwitch(io.github.externalvnc.common.DisplaySwitchCommand command) { return false; }
    boolean requestDesktopResize(int width, int height);
    default RemoteResolution resolution() { return RemoteResolution.unavailable(); }
    default io.github.externalvnc.common.QualifiedResolution qualifiedResolution() {
        return io.github.externalvnc.common.QualifiedResolution.UNAVAILABLE;
    }
    default ResolutionEvidence resolutionEvidence() { return ResolutionEvidence.disconnected(); }
    default boolean requestResolutionProbe(ResolutionEvidence consent, RemoteResolution.Size size) { return false; }
    default boolean restoreResolutionProbe(ResolutionEvidence consent) { return false; }
    default boolean restoreDesktopResolution() { return false; }
    default void resolutionFrameApplied(long generation, int width, int height) { }
    boolean requestFullRefresh();
    default boolean requestRefresh(RefreshReason reason) { return requestFullRefresh(); }
    default boolean requestRefresh(RefreshReason reason, OperationIdentity identity) { return requestRefresh(reason); }
    default void cancelPendingRefresh(OperationIdentity identity) { }
    default boolean requestLocalFrameSnapshot() { return false; }
    default boolean requestLocalFrameSnapshot(long expectedGeneration) { return requestLocalFrameSnapshot(); }
    default boolean requestLocalFrameSnapshot(OperationIdentity identity) {
        return requestLocalFrameSnapshot(identity.frame().frameGeneration());
    }
    default boolean supportsFrameCapture() { return false; }
    /** Called off the UI thread. The returned batch must be finished even when the output changes. */
    default FrameCapture captureFrame(long generation, boolean baseline) { return null; }

    default FrameCapture captureFrame(OperationIdentity.SessionIdentity session, long generation, boolean baseline) {
        return captureFrame(generation, baseline);
    }
    /** Native-capable consumers provide the actual output allocation generation. */
    default FrameDelivery captureDelivery(OperationIdentity.SessionIdentity session, long generation,
                                          long outputGeneration, boolean baseline) {
        return FrameDelivery.of(captureFrame(session, generation, baseline));
    }
    default void trimFrameBuffers() { }
    void setPointerViewport(int x, int y, int width, int height);
    InputResult sendAbsoluteMove(int x, int y);
    InputResult sendRelativeMove(float dx, float dy);
    default void resetPointerMotion() { }
    InputResult setButtons(int mask);
    InputResult click(int button);
    InputResult scrollSteps(boolean up, int count);
    default InputResult touchpadScrollSteps(boolean up, int count) { return scrollSteps(up, count); }
    default void discardScroll(boolean touchpad) {
        if (touchpad) discardTouchpadScroll();
    }
    default void discardTouchpadScroll() { }
    default InputResult trackpadSwipe(TrackpadSwipe swipe) { return InputResult.IGNORED; }
    default InputResult pinchZoom(boolean zoomIn, TrackpadPinchAction action) { return InputResult.IGNORED; }
    default InputResult horizontalScroll(boolean left, int steps) { return InputResult.IGNORED; }
    InputResult sendKey(int keysym, boolean pressed);

    /** Repeat belongs to an already admitted physical press, never a new logical key. */
    default InputResult sendHardwareKey(int keysym, boolean pressed, boolean repeat) {
        return repeat ? InputResult.IGNORED : sendKey(keysym, pressed);
    }
    default boolean allowsTrafficExperiment(TrafficExperiment experiment) { return false; }
    default boolean requestApplePushThrottle(int intervalMs, boolean experimentalAuthorized,
                                             long baselineBps, double baselineFps) { return false; }
    default boolean requestAppleRequestPaced(boolean experimentalAuthorized,
                                             long baselineBps, double baselineFps) { return false; }
    default boolean requestAppleRegionSubscription(int x, int y, int w, int h,
                                                   boolean experimentalAuthorized,
                                                   long baselineBps, double baselineFps) { return false; }
    default boolean rollbackApplePush(String reason) { return false; }
    default io.github.externalvnc.common.TrafficControlMode.ApplePushStatus evaluateApplePushVerification(
            long observedBps, double observedFps) {
        return io.github.externalvnc.common.TrafficControlMode.ApplePushStatus.standardRfb();
    }
    default io.github.externalvnc.common.TrafficControlMode.ApplePushStatus evaluateApplePushVerification(
            long observedBps, double observedFps, int receivedFrames) {
        return evaluateApplePushVerification(observedBps, observedFps);
    }
    default io.github.externalvnc.common.TrafficControlMode.ApplePushStatus applePushStatus() {
        return io.github.externalvnc.common.TrafficControlMode.ApplePushStatus.standardRfb();
    }
    default boolean requestRuntimeEncodingSwitch(EncodingMode target, boolean experimentalAuthorized,
                                                 long switchToken) { return false; }
    default boolean requestAutomaticEncodingSwitch(EncodingMode target, long switchToken) { return false; }
    default void notifyFrameAppliedForEncodingSwitch(long generation, long sequence) { }
    default void notifyFrameAppliedForEncodingSwitch(long switchGeneration, long generation, long sequence) {
        notifyFrameAppliedForEncodingSwitch(generation, sequence);
    }
    default void cancelRuntimeEncodingSwitch(String reason) { }
    default void cancelRuntimeEncodingSwitch(long switchToken, String reason) {
        cancelRuntimeEncodingSwitch(reason);
    }
    void releaseInput();
    void closeAfterInput();
    default void closeWithReason(io.github.externalvnc.common.TransportCloseReason reason, boolean graceful) {
        if (graceful) closeAfterInput();
        else close();
    }
    @Override void close();
}
