package io.github.externalvnc.domain;

import java.util.Collections;
import java.util.List;
import io.github.externalvnc.common.AuthMode;
import io.github.externalvnc.common.BusinessException;
import io.github.externalvnc.common.ConnectionProfile;
import io.github.externalvnc.common.DesktopEvents;
import io.github.externalvnc.common.EncodingMode;
import io.github.externalvnc.common.RemoteDisplay;
import io.github.externalvnc.common.RefreshReason;
import io.github.externalvnc.common.TrafficExperiment;
import io.github.externalvnc.common.OperationIdentity;
import io.github.externalvnc.repo.RemoteConnection;

/** The foreground control area is the only owner of permission to forward interactive input.
 * Commands and lifecycle transitions are serialized by the service's UI dispatcher. */
public final class RemoteSession {
    private final RemoteConnection.Factory connections;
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
    public void end(boolean graceful) {
        if (transport != null) {
            if (graceful) transport.closeAfterInput();
            else transport.close();
        }
        transport = null;
        ready = false;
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

    public void releaseInput() { if (ready) transport.releaseInput(); }
    public boolean acceptsInput() { return ready && synchronizedFrame && controlFocused; }

    public boolean key(int sym, boolean down) {
        if (!acceptsInput() || sym == 0) return false;
        return transport.sendKey(sym, down).accepted();
    }
    public void move(int x, int y) { if (acceptsInput()) transport.sendAbsoluteMove(x, y); }
    public void moveRelative(float dx, float dy) { if (acceptsInput()) transport.sendRelativeMove(dx, dy); }
    public void buttons(int mask) { if (acceptsInput()) transport.setButtons(mask); }
    public void click(int button) { if (acceptsInput()) transport.click(button); }
    public void scroll(boolean up, int steps) { if (acceptsInput()) transport.scrollSteps(up, steps); }

    public int frameWidth() { return ready ? transport.getFramebufferWidth() : 0; }
    public int frameHeight() { return ready ? transport.getFramebufferHeight() : 0; }
    public int interactionWidth() { return ready ? transport.getInteractionWidth() : 0; }
    public int interactionHeight() { return ready ? transport.getInteractionHeight() : 0; }
    public void viewport(int x, int y, int w, int h) {
        if (ready) transport.setPointerViewport(x, y, w, h);
    }
    public boolean redraw(RefreshReason reason) { return ready && transport.requestRefresh(reason); }
    public boolean redraw(RefreshReason reason, OperationIdentity identity) {
        RemoteConnection connection = transport;
        return ready && connection != null && connection.requestRefresh(reason, identity);
    }
    public void cancelPendingRefresh(OperationIdentity identity) {
        RemoteConnection connection = transport;
        if (ready && connection != null) connection.cancelPendingRefresh(identity);
    }
    public boolean requestLocalFrameSnapshot() { return ready && transport.requestLocalFrameSnapshot(); }
    public boolean requestLocalFrameSnapshot(long expectedGeneration) {
        return ready && transport.requestLocalFrameSnapshot(expectedGeneration);
    }
    public boolean requestLocalFrameSnapshot(OperationIdentity identity) {
        RemoteConnection connection = transport;
        return ready && connection != null && connection.requestLocalFrameSnapshot(identity);
    }
    public boolean supportsFrameCapture() {
        RemoteConnection connection = transport;
        return connection != null && connection.supportsFrameCapture();
    }

    public io.github.externalvnc.common.FrameCapture captureFrame(long generation, boolean baseline) {
        RemoteConnection connection = transport;
        return ready && connection != null ? connection.captureFrame(generation, baseline) : null;
    }
    public boolean resize(int w, int h) { return ready && transport.requestDesktopResize(w, h); }
    public boolean canResize() { return ready && transport.supportsRemoteResize(); }
    public io.github.externalvnc.common.RemoteResolution resolution() {
        RemoteConnection connection = transport;
        return ready && connection != null ? connection.resolution()
                : io.github.externalvnc.common.RemoteResolution.unavailable();
    }
    public boolean restoreResolution() { return ready && transport.restoreDesktopResolution(); }
    public void resolutionFrameApplied(long generation, int width, int height) {
        if (canResize()) transport.resolutionFrameApplied(generation, width, height);
    }
    public boolean canSwitch() { return ready && transport.supportsDisplaySwitch(); }
    public boolean selectDisplay(Long id) { return ready && transport.selectAppleDisplay(id); }
    public List<RemoteDisplay> displays() {
        return ready ? transport.getRemoteDisplays() : Collections.emptyList();
    }
    public void setTargetFps(int fps) { if (transport != null) transport.setTargetFps(fps); }
    public boolean allowsTrafficExperiment(TrafficExperiment experiment) {
        return ready && transport.allowsTrafficExperiment(experiment);
    }

    public boolean requestApplePushThrottle(int intervalMs, boolean authorized,
                                            long baselineBps, double baselineFps) {
        return ready && transport.requestApplePushThrottle(intervalMs, authorized, baselineBps, baselineFps);
    }
    public boolean requestAppleRequestPaced(boolean authorized, long baselineBps, double baselineFps) {
        return ready && transport.requestAppleRequestPaced(authorized, baselineBps, baselineFps);
    }
    public boolean requestAppleRegionSubscription(int x, int y, int w, int h, boolean authorized,
                                                  long baselineBps, double baselineFps) {
        return ready && transport.requestAppleRegionSubscription(x, y, w, h, authorized, baselineBps, baselineFps);
    }
    public boolean rollbackApplePush(String reason) {
        return ready && transport.rollbackApplePush(reason);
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
        return ready ? transport.applePushStatus()
                : io.github.externalvnc.common.TrafficControlMode.ApplePushStatus.standardRfb();
    }
    public boolean requestAutomaticEncodingSwitch(EncodingMode target, long switchToken) {
        return ready && transport.requestAutomaticEncodingSwitch(target, switchToken);
    }
    public void notifyFrameAppliedForEncodingSwitch(long switchGeneration, long generation, long sequence) {
        if (ready) transport.notifyFrameAppliedForEncodingSwitch(switchGeneration, generation, sequence);
    }
    public void cancelRuntimeEncodingSwitch(long switchToken, String reason) {
        if (ready) transport.cancelRuntimeEncodingSwitch(switchToken, reason);
    }
    public void cancelRuntimeEncodingSwitch(String reason) {
        if (ready) transport.cancelRuntimeEncodingSwitch(reason);
    }
}
