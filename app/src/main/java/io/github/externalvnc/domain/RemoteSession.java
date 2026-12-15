package io.github.externalvnc.domain;

import io.github.externalvnc.common.TrackpadPinchAction;
import io.github.externalvnc.common.TrackpadSwipe;

import java.util.Collections;
import java.util.List;
import java.util.function.Consumer;
import java.util.function.Function;
import io.github.externalvnc.common.AuthMode;
import io.github.externalvnc.common.BusinessException;
import io.github.externalvnc.common.ConnectionProfile;
import io.github.externalvnc.common.DesktopEvents;
import io.github.externalvnc.common.EncodingMode;
import io.github.externalvnc.common.FrameDelivery;
import io.github.externalvnc.common.InputResult;
import io.github.externalvnc.common.RemoteResolution;
import io.github.externalvnc.common.RemoteDisplay;
import io.github.externalvnc.common.RefreshReason;
import io.github.externalvnc.common.TrafficExperiment;
import io.github.externalvnc.common.TransportCloseReason;
import io.github.externalvnc.common.OperationIdentity;
import io.github.externalvnc.repo.RemoteConnection;

/** The foreground control area is the only owner of permission to forward interactive input.
 * Commands and lifecycle transitions are serialized by the service's UI dispatcher. */
public final class RemoteSession {
    private final RemoteConnection.Factory connections;
    private final RemoteResolutionControl resize = new RemoteResolutionControl(this::readyTransport);
    private volatile RemoteConnection transport;
    private volatile boolean ready;
    private boolean controlFocused, synchronizedFrame;

    public RemoteSession(RemoteConnection.Factory connections) { this.connections = connections; }

    public Runnable start(ConnectionProfile profile, String username, String password, AuthMode mode,
                          int fps, boolean fastColor, DesktopEvents events) {
        return start(profile, username, password, mode, fps, fastColor, EncodingMode.AUTO, events);
    }

    public Runnable start(ConnectionProfile profile, String username, String password, AuthMode mode,
                          int fps, boolean fastColor, EncodingMode encodingMode, DesktopEvents events) {
        if (transport != null) throw new IllegalStateException("Session already running");
        mode.requireCredentials(username, password, BusinessException.AuthPhase.PREFLIGHT);
        transport = connections.create(profile, username, password, mode, events);
        transport.setTargetFps(fps);
        transport.setFastColor(fastColor);
        transport.setEncodingMode(encodingMode == null ? EncodingMode.AUTO : encodingMode);
        return transport::runBlocking;
    }

    public void connected() { ready = true; }
    public void end(boolean graceful) { end(graceful, TransportCloseReason.UNKNOWN); }

    public void end(boolean graceful, TransportCloseReason reason) {
        if (transport != null) transport.closeWithReason(reason, graceful);
        ready = false;
        transport = null;
        synchronizedFrame = false;
    }

    public void synchronizedFrame(boolean valid) {
        if (synchronizedFrame && !valid) releaseInput();
        synchronizedFrame = valid;
    }

    public void focus(boolean focused) {
        if (controlFocused && !focused) releaseInput();
        controlFocused = focused;
    }

    public void releaseInput() { forReady(RemoteConnection::releaseInput); }
    public void resetPointerMotion() { forReady(RemoteConnection::resetPointerMotion); }
    public boolean acceptsInput() { return ready && synchronizedFrame && controlFocused; }

    public boolean key(int sym, boolean down) {
        if (!acceptsInput() || sym == 0) return false;
        return transport.sendKey(sym, down).accepted();
    }
    public boolean hardwareKey(int sym, boolean down, boolean repeat) {
        if (!acceptsInput() || sym == 0) return false;
        InputResult result = transport.sendHardwareKey(sym, down, repeat);
        // Consume obsolete edges inside the focused remote control so they
        // cannot turn into a local shortcut or a second delivery path.
        return result.accepted() || result == InputResult.IGNORED;
    }

    public void move(int x, int y) { forwardInput(c -> c.sendAbsoluteMove(x, y)); }
    public void moveRelative(float dx, float dy) { forwardInput(c -> c.sendRelativeMove(dx, dy)); }
    private void forwardInput(Consumer<RemoteConnection> send) {
        if (acceptsInput()) send.accept(transport);
    }
    public void buttons(int mask) { forwardInput(c -> c.setButtons(mask)); }
    public void click(int button) { forwardInput(c -> c.click(button)); }
    public void scroll(boolean up, int steps) { forwardInput(c -> c.scrollSteps(up, steps)); }
    public void trackpadSwipe(TrackpadSwipe swipe) { forwardInput(c -> c.trackpadSwipe(swipe)); }
    public void pinchZoom(boolean zoomIn, TrackpadPinchAction action) {
        forwardInput(c -> c.pinchZoom(zoomIn, action));
    }
    public void horizontalScroll(boolean left, int count) {
        forwardInput(c -> c.horizontalScroll(left, count));
    }

    public void scrollTouchpad(boolean up, int steps) { forwardInput(c -> c.touchpadScrollSteps(up, steps)); }
    public void discardScroll(boolean touchpad) { forReady(connection -> connection.discardScroll(touchpad)); }

    public int frameWidth() { return whenReady(RemoteConnection::getFramebufferWidth, 0); }
    public int frameHeight() { return whenReady(RemoteConnection::getFramebufferHeight, 0); }
    public int interactionWidth() { return whenReady(RemoteConnection::getInteractionWidth, 0); }
    public void viewport(int x, int y, int w, int h) {
        forReady(connection -> connection.setPointerViewport(x, y, w, h));
    }
    public boolean redraw(RefreshReason reason) { return whenReady(connection -> connection.requestRefresh(reason), false); }
    public boolean redraw(RefreshReason reason, OperationIdentity identity) {
        return whenReady(connection -> connection.requestRefresh(reason, identity), false);
    }
    public void cancelPendingRefresh(OperationIdentity identity) {
        forReady(connection -> connection.cancelPendingRefresh(identity));
    }
    public boolean requestLocalFrameSnapshot() { return whenReady(RemoteConnection::requestLocalFrameSnapshot, false); }
    public boolean requestLocalFrameSnapshot(long expectedGeneration) {
        return whenReady(connection -> connection.requestLocalFrameSnapshot(expectedGeneration), false);
    }
    public boolean requestLocalFrameSnapshot(OperationIdentity identity) {
        return whenReady(connection -> connection.requestLocalFrameSnapshot(identity), false);
    }
    public boolean supportsFrameCapture() {
        return whenReady(RemoteConnection::supportsFrameCapture, false);
    }

    public FrameDelivery captureDelivery(OperationIdentity.SessionIdentity identity, long generation, long output, boolean baseline) {
        return whenReady(connection -> connection.captureDelivery(identity, generation, output, baseline), null);
    }

    public void trimFrameBuffers() { forReady(RemoteConnection::trimFrameBuffers); }
    private RemoteConnection readyTransport() { return ready ? transport : null; }
    public boolean resize(int w, int h) { return whenReady(connection -> connection.requestDesktopResize(w, h), false); }
    public boolean canResize() { return whenReady(RemoteConnection::supportsRemoteResize, false); }
    public RemoteResolution resolution() {
        return whenReady(RemoteConnection::resolution, RemoteResolution.unavailable());
    }

    public RemoteResolutionControl resolutionControl() { return resize; }

    private <T> T whenReady(Function<RemoteConnection, T> call, T defaultValue) {
        RemoteConnection connection = readyTransport();
        return connection == null ? defaultValue : call.apply(connection);
    }
    private void forReady(Consumer<RemoteConnection> action) {
        RemoteConnection connection = readyTransport();
        if (connection != null) action.accept(connection);
    }

    public boolean restoreResolution() { return whenReady(RemoteConnection::restoreDesktopResolution, false); }
    public void resolutionFrameApplied(long generation, int width, int height) {
        forReady(connection -> connection.resolutionFrameApplied(generation, width, height));
    }
    public boolean canSwitch() { return whenReady(RemoteConnection::supportsDisplaySwitch, false); }
    public boolean submitDisplaySwitch(io.github.externalvnc.common.DisplaySwitchCommand command) {
        return whenReady(connection -> connection.submitDisplaySwitch(command), false);
    }
    public List<RemoteDisplay> displays() {
        return whenReady(RemoteConnection::getRemoteDisplays, Collections.emptyList());
    }
    public void setTargetFps(int fps) { if (transport != null) transport.setTargetFps(fps); }
    public boolean allowsTrafficExperiment(TrafficExperiment experiment) {
        return whenReady(connection -> connection.allowsTrafficExperiment(experiment), false);
    }

    public boolean requestApplePushThrottle(int intervalMs, boolean authorized,
                                            long baselineBps, double baselineFps) {
        return whenReady(connection -> connection.requestApplePushThrottle(
                intervalMs, authorized, baselineBps, baselineFps), false);
    }
    public boolean requestAppleRequestPaced(boolean authorized, long baselineBps, double baselineFps) {
        return whenReady(connection -> connection.requestAppleRequestPaced(authorized, baselineBps, baselineFps), false);
    }
    public boolean requestAppleRegionSubscription(int x, int y, int w, int h, boolean authorized,
                                                  long baselineBps, double baselineFps) {
        return whenReady(connection -> connection.requestAppleRegionSubscription(
                x, y, w, h, authorized, baselineBps, baselineFps), false);
    }
    public boolean rollbackApplePush(String reason) {
        return whenReady(connection -> connection.rollbackApplePush(reason), false);
    }
    public io.github.externalvnc.common.TrafficControlMode.ApplePushStatus evaluateApplePushVerification(
            long observedBps, double observedFps) {
        return ready ? transport.evaluateApplePushVerification(observedBps, observedFps)
                : io.github.externalvnc.common.TrafficControlMode.ApplePushStatus.standardRfb();
    }
    public io.github.externalvnc.common.TrafficControlMode.ApplePushStatus evaluateApplePushVerification(
            long observedBps, double observedFps, int receivedFrames) {
        return ready ? transport.evaluateApplePushVerification(observedBps, observedFps, receivedFrames)
                : io.github.externalvnc.common.TrafficControlMode.ApplePushStatus.standardRfb();
    }
    public io.github.externalvnc.common.TrafficControlMode.ApplePushStatus applePushStatus() {
        return whenReady(RemoteConnection::applePushStatus,
                io.github.externalvnc.common.TrafficControlMode.ApplePushStatus.standardRfb());
    }
    public boolean requestAutomaticEncodingSwitch(EncodingMode target, long switchToken) {
        return whenReady(connection -> connection.requestAutomaticEncodingSwitch(target, switchToken), false);
    }
    public void notifyFrameAppliedForEncodingSwitch(long switchGeneration, long generation, long sequence) {
        forReady(connection -> connection.notifyFrameAppliedForEncodingSwitch(switchGeneration, generation, sequence));
    }
    public void cancelRuntimeEncodingSwitch(long switchToken, String reason) {
        forReady(connection -> connection.cancelRuntimeEncodingSwitch(switchToken, reason));
    }
    public void cancelRuntimeEncodingSwitch(String reason) {
        forReady(connection -> connection.cancelRuntimeEncodingSwitch(reason));
    }
}
