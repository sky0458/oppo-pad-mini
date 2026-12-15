package io.github.externalvnc.repo.manager.rdp;

import io.github.externalvnc.common.AuthMode;
import io.github.externalvnc.common.BusinessException;
import io.github.externalvnc.common.BusinessException.AuthPhase;
import io.github.externalvnc.common.BusinessException.Code;
import io.github.externalvnc.common.ConnectionProfile;
import io.github.externalvnc.common.DesktopEvents;
import io.github.externalvnc.common.FrameDelivery;
import io.github.externalvnc.common.FramePipelineProgress;
import io.github.externalvnc.common.LogLevel;
import io.github.externalvnc.common.OperationIdentity.SessionIdentity;
import io.github.externalvnc.common.RdpAccountName;
import io.github.externalvnc.common.RemoteDisplay;
import io.github.externalvnc.common.TransportClose;
import io.github.externalvnc.common.TransportCloseReason;
import java.io.File;
import java.security.GeneralSecurityException;
import java.util.List;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;

/** One authenticated FreeRDP transport and one ordered owner. No library code is entered from Surface callbacks. */
final class RdpClient extends RdpInputAdapter {
    private static final ScheduledThreadPoolExecutor CLOSE_TIMEOUT = makeTimer();
    private static final long GRACEFUL_CLOSE_MS = 500;
    private static final long FIRST_FRAME_TIMEOUT_MS = 10_000;

    private final ConnectionProfile profile;
    private final DesktopEvents sink;
    private final FramePipelineProgress pipeline;
    private final RdpOutput output;
    private final Supplier<File> appPrivateDirectory;
    private String user, password;
    private long nativeHandle;
    private volatile boolean live, closing;
    private TransportCloseReason requested = TransportCloseReason.UNKNOWN;
    private ScheduledFuture<?> timeout, baselineTimeout;
    private BusinessException terminalError;

    RdpClient(ConnectionProfile profile, String user, String password, DesktopEvents sink, Supplier<File> appPrivateDirectory) {
        this.profile = profile;
        this.appPrivateDirectory = appPrivateDirectory;
        this.user = user == null ? "" : user;
        this.password = password == null ? "" : password;
        this.sink = sink;
        SessionIdentity identity = sink.sessionIdentity();
        if (identity == null || !sink.usesNativeSurfaceDelivery()) throw new BusinessException(Code.RDP_UNAVAILABLE);
        var existing = sink.pipelineProgress();
        pipeline = existing == null ? new FramePipelineProgress(identity.transportEpoch(), System::nanoTime) : existing;
        output = new RdpOutput(this, sink, identity, pipeline, this::resetInputGeometry, this::cancelBaselineTimeout, RdpOutput.NATIVE);
        resetInputGeometry(RdpFrames.MAX_WIDTH, RdpFrames.MAX_HEIGHT);
    }

    private static ScheduledThreadPoolExecutor makeTimer() {
        var tasks = new ScheduledThreadPoolExecutor(1, task -> {
            Thread t = new Thread(task, "rdp-close");
            t.setDaemon(true);
            return t;
        });
        tasks.setRemoveOnCancelPolicy(true);
        return tasks;
    }

    @Override public void runBlocking() {
        BusinessException failure = null;
        try {
            long handle = open();
            if (handle > 0) runOwner(handle);
        } catch (BusinessException error) {
            failure = error;
        } catch (OutOfMemoryError error) {
            failure = new BusinessException(Code.FRAMEBUFFER_MEMORY_LIMIT, error);
        } catch (RuntimeException | LinkageError error) {
            failure = new BusinessException(Code.INTERNAL_ERROR, error);
        } finally {
            finish(failure);
        }
    }

    private synchronized long open() {
        if (closing) return 0;
        if (user.isBlank() || password.isEmpty()) {
            throw BusinessException.authRequired(AuthMode.AUTO, AuthPhase.PREFLIGHT, user.isBlank(), password.isEmpty());
        }
        if (!RdpNativeBridge.available()) throw new BusinessException(Code.RDP_UNAVAILABLE);
        try {
            var account = RdpAccountName.parse(user);
            var verifier = new RdpCertificateVerifier(profile.host, profile.port, profile.serverCertificateSha256);
            nativeHandle = RdpNativeBridge.nativeOpen(profile.host, profile.port, account.username(), account.domain(), password,
                    RdpFrames.MAX_WIDTH, RdpFrames.MAX_HEIGHT, verifier, RdpStorage.initialize(appPrivateDirectory.get()));
            if (nativeHandle == 0) throw new BusinessException(Code.RDP_UNAVAILABLE);
            return nativeHandle;
        } catch (GeneralSecurityException | IllegalArgumentException error) {
            throw new BusinessException(Code.RDP_CERTIFICATE_REJECTED, error);
        } finally {
            user = password = "";
        }
    }

    private void runOwner(long handle) {
        int status = RdpNativeBridge.nativeConnect(handle);
        if (closing) return;
        if (status != 0) throw RdpFailures.connect(status);
        synchronized (this) {
            if (closing) return;
            live = true;
            baselineTimeout = CLOSE_TIMEOUT.schedule(this::expireBaseline, FIRST_FRAME_TIMEOUT_MS, TimeUnit.MILLISECONDS);
        }
        sink.onFrameGeneration(output.generation());
        sink.onNegotiated(AuthMode.AUTO, false, false);
        sink.onConnected("RDP", output.width(), output.height());
        sink.onDiagnostic(LogLevel.INFO, "RDP", "route=FREERDP_NLA graphics=GDI_RGBA auth=TLS_VERIFIED");
        output.publish(handle);

        new RdpWirePump(handle, input, () -> closing, () -> output.publish(handle), RdpWirePump.NATIVE).run();
    }

    private synchronized void expireBaseline() {
        if (!closing && live && !output.ready()) {
            terminalError = new BusinessException(Code.RDP_BASELINE_UNAVAILABLE);
            abort();
        }
    }

    private synchronized void cancelBaselineTimeout() {
        if (baselineTimeout != null) baselineTimeout.cancel(false);
        baselineTimeout = null;
    }

    private void finish(BusinessException failure) {
        BusinessException report;
        TransportCloseReason reason;
        long closingHandle;
        boolean connected;
        synchronized (this) {
            if (timeout != null) timeout.cancel(false);
            cancelBaselineTimeout();
            closingHandle = nativeHandle;
            nativeHandle = 0; // No UI-thread wake or abort can enter this pointer after the lock.
            report = terminalError == null ? failure : terminalError;
            reason = requested;
            closing = true;
            connected = live;
            live = false;
            user = password = "";
        }
        try {
            if (closingHandle != 0) RdpNativeBridge.nativeClose(closingHandle);
        } finally {
            output.close();
            if (report != null) {
                sink.onDiagnostic(LogLevel.WARN, "CONNECT", RdpFailures.diagnostic(report.code(), connected));
                sink.onError(report);
            }
            sink.onTransportClose(new TransportClose(reason == TransportCloseReason.UNKNOWN
                    ? TransportCloseReason.READER_IO : reason, reason, report == null ? null : report.code(),
                    null, null, -1, -1));
            sink.onDisconnected();
        }
    }

    @Override public boolean supportsFrameCapture() { return true; }

    @Override public FrameDelivery captureDelivery(SessionIdentity session, long generation, long revision, boolean baseline) {
        return live ? output.capture(session, generation, revision, baseline) : null;
    }

    @Override public boolean requestLocalFrameSnapshot() {
        return live && output.replay();
    }

    @Override public boolean requestFullRefresh() { return false; } // Never misreport local replay as remote refresh.

    @Override public void setFastColor(boolean enabled) { }
    @Override public void setTargetFps(int fps) { } // RDP is server-driven; local presentation is common.
    @Override public int getFramebufferWidth() { return output.width(); }
    @Override public int getFramebufferHeight() { return output.height(); }
    @Override public int getInteractionWidth() { return getFramebufferWidth(); }
    @Override public int getInteractionHeight() { return getFramebufferHeight(); }
    @Override public List<RemoteDisplay> getRemoteDisplays() { return List.of(); }
    @Override public boolean supportsDisplaySwitch() { return false; }
    @Override public boolean supportsRemoteResize() { return false; }
    @Override public boolean selectAppleDisplay(Long id) { return false; }
    @Override public boolean requestDesktopResize(int width, int height) { return false; }

    @Override synchronized boolean inputOpen() { return live && !closing && nativeHandle != 0 && output.ready(); }

    @Override synchronized void writerWake() { RdpNativeBridge.nativeWake(nativeHandle); }

    @Override void pointerChanged(int x, int y) {
        output.pointerMoved(x, y);
    }

    @Override void inputAccepted(FramePipelineProgress.InputKind kind) {
        if (kind != FramePipelineProgress.InputKind.NONE) pipeline.recordMeaningfulInputAccepted(kind, pipeline.nowNs());
    }

    @Override synchronized void inputCongested() {
        terminalError = new BusinessException(Code.INPUT_BACKLOG);
        sink.onInputBacklog();
        closeAfterInput();
    }

    @Override public synchronized void closeAfterInput() {
        if (closing) return;
        closing = true;
        if (live && nativeHandle != 0 && input.release(true)) {
            RdpNativeBridge.nativeWake(nativeHandle);
            timeout = CLOSE_TIMEOUT.schedule(this::abort, GRACEFUL_CLOSE_MS, TimeUnit.MILLISECONDS);
        } else abort();
    }

    @Override public synchronized void closeWithReason(TransportCloseReason reason, boolean graceful) {
        requested = reason;
        if (graceful) closeAfterInput();
        else abort();
    }

    @Override public synchronized void close() { abort(); }

    private synchronized void abort() {
        closing = true;
        if (nativeHandle != 0) RdpNativeBridge.nativeAbort(nativeHandle);
    }
}
