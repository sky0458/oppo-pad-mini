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
import io.github.externalvnc.common.RemoteDisplay;
import io.github.externalvnc.common.TransportClose;
import io.github.externalvnc.common.TransportCloseReason;
import java.security.GeneralSecurityException;
import java.util.List;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

/** One authenticated FreeRDP transport and one ordered owner. No library code is entered from Surface callbacks. */
final class RdpClient extends RdpInputAdapter {
    private static final ScheduledThreadPoolExecutor CLOSE_TIMEOUT = makeTimer();
    private static final long GRACEFUL_CLOSE_MS = 500;
    private static final long FIRST_FRAME_TIMEOUT_MS = 10_000;

    private final ConnectionProfile profile;
    private final DesktopEvents sink;
    private final SessionIdentity identity;
    private final FramePipelineProgress pipeline;
    private final RdpFrames frames = new RdpFrames();
    private final int[] size = new int[2];
    private record Geometry(long generation, int width, int height) { }
    private volatile Geometry geometry = new Geometry(1, RdpFrames.MAX_WIDTH, RdpFrames.MAX_HEIGHT);
    private String user, password;
    private long nativeHandle;
    private volatile boolean live, closing;
    private TransportCloseReason requested = TransportCloseReason.UNKNOWN;
    private ScheduledFuture<?> timeout, baselineTimeout;
    private BusinessException terminalError;

    RdpClient(ConnectionProfile profile, String user, String password, DesktopEvents sink) {
        this.profile = profile;
        this.user = user == null ? "" : user;
        this.password = password == null ? "" : password;
        this.sink = sink;
        identity = sink.sessionIdentity();
        if (identity == null || !sink.usesNativeSurfaceDelivery()) throw new BusinessException(Code.RDP_UNAVAILABLE);
        var existing = sink.pipelineProgress();
        pipeline = existing == null ? new FramePipelineProgress(identity.transportEpoch(), System::nanoTime) : existing;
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
            var verifier = new RdpCertificateVerifier(profile.host, profile.port, profile.serverCertificateSha256);
            nativeHandle = RdpNativeBridge.nativeOpen(profile.host, profile.port, user, password,
                    RdpFrames.MAX_WIDTH, RdpFrames.MAX_HEIGHT, verifier);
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
        if (status != 0) throw connectError(status);
        synchronized (this) {
            if (closing) return;
            live = true;
            baselineTimeout = CLOSE_TIMEOUT.schedule(this::expireBaseline, FIRST_FRAME_TIMEOUT_MS, TimeUnit.MILLISECONDS);
        }
        sink.onFrameGeneration(geometry.generation());
        sink.onNegotiated(AuthMode.AUTO, false, false);
        sink.onConnected("RDP", geometry.width(), geometry.height());
        sink.onDiagnostic(LogLevel.INFO, "RDP", "route=FREERDP_NLA graphics=GDI_RGBA auth=TLS_VERIFIED");
        publish(handle);

        while (drain(handle)) {
            int result = RdpNativeBridge.nativeAwait(handle);
            if (result < 0) break;
            if (result > 0) publish(handle);
        }
        if (!closing) throw new BusinessException(Code.CONNECTION_FAILED);
    }

    private static BusinessException connectError(int status) {
        return switch (status) {
            case -2 -> BusinessException.authRejected(AuthMode.AUTO);
            case -3 -> new BusinessException(Code.RDP_CERTIFICATE_REJECTED);
            case -4 -> new BusinessException(Code.AUTH_UNSUPPORTED);
            default -> new BusinessException(Code.CONNECTION_FAILED);
        };
    }

    private boolean drain(long handle) {
        // One bounded queue window; continuous movement must not starve protocol reads.
        for (int jobs = 0; jobs < 64; jobs++) {
            var batch = input.poll();
            if (batch == null) return !closing;
            for (var packet : batch.packets()) {
                if (!RdpNativeBridge.nativeInput(handle, packet.kind(), packet.code(), packet.x(), packet.y())) return false;
            }
            if (batch.close()) return false;
        }
        if (input.pending() > 0) RdpNativeBridge.nativeWake(handle);
        return true;
    }

    private void publish(long handle) {
        long sequence = RdpNativeBridge.nativeDescribe(handle, size);
        if (sequence <= 0) return;
        Geometry current = updateGeometry(size[0], size[1]);
        long now = pipeline.nowNs();
        var meta = frames.publish(identity, current.generation(), current.width(), current.height(), sequence, now,
                (pixels, w, h) -> RdpNativeBridge.nativeSnapshot(handle, pixels, w, h));
        if (meta == null) return;
        cancelBaselineTimeout();
        pipeline.recordValidPixelDecoded(now, false, false);
        pipeline.recordNativeFrameCommitted(meta, sequence);
        pipeline.recordObservedEncoding("RDP_GDI");
        sink.onFrameAvailable(current.generation(), sequence == 1);
    }

    private synchronized void expireBaseline() {
        if (!closing && live && !frames.hasFrame()) {
            terminalError = new BusinessException(Code.RDP_BASELINE_UNAVAILABLE);
            abort();
        }
    }

    private synchronized void cancelBaselineTimeout() {
        if (baselineTimeout != null) baselineTimeout.cancel(false);
        baselineTimeout = null;
    }

    private synchronized Geometry updateGeometry(int width, int height) {
        if (!RdpFrames.fits(width, height)) throw new BusinessException(Code.FRAMEBUFFER_MEMORY_LIMIT);
        Geometry previous = geometry;
        if (previous.width() == width && previous.height() == height) return previous;
        Geometry now = new Geometry(previous.generation() + 1, width, height);
        geometry = now;
        resetInputGeometry(width, height);
        sink.onFrameGeneration(now.generation());
        sink.onFramebufferGeometryChanged(width, height, null);
        return now;
    }

    private void finish(BusinessException failure) {
        BusinessException report;
        TransportCloseReason reason;
        long closingHandle;
        synchronized (this) {
            if (timeout != null) timeout.cancel(false);
            cancelBaselineTimeout();
            closingHandle = nativeHandle;
            nativeHandle = 0; // No UI-thread wake or abort can enter this pointer after the lock.
            report = terminalError == null ? failure : terminalError;
            reason = requested;
            closing = true;
            live = false;
            user = password = "";
        }
        try {
            if (closingHandle != 0) RdpNativeBridge.nativeClose(closingHandle);
        } finally {
            frames.close();
            if (report != null) sink.onError(report);
            sink.onTransportClose(new TransportClose(reason == TransportCloseReason.UNKNOWN
                    ? TransportCloseReason.READER_IO : reason, reason, report == null ? null : report.code(),
                    null, null, -1, -1));
            sink.onDisconnected();
        }
    }

    @Override public boolean supportsFrameCapture() { return true; }

    @Override public FrameDelivery captureDelivery(SessionIdentity session, long generation, long revision, boolean baseline) {
        return !live || !identity.equals(session) ? null : frames.acquire(session, generation, revision, baseline);
    }

    @Override public boolean requestLocalFrameSnapshot() {
        if (!live || !frames.hasFrame()) return false;
        sink.onFrameAvailable(geometry.generation(), true);
        return true;
    }

    @Override public boolean requestFullRefresh() { return false; } // Never misreport local replay as remote refresh.

    @Override public void setFastColor(boolean enabled) { }
    @Override public void setTargetFps(int fps) { } // RDP is server-driven; local presentation is common.
    @Override public int getFramebufferWidth() { return geometry.width(); }
    @Override public int getFramebufferHeight() { return geometry.height(); }
    @Override public int getInteractionWidth() { return getFramebufferWidth(); }
    @Override public int getInteractionHeight() { return getFramebufferHeight(); }
    @Override public List<RemoteDisplay> getRemoteDisplays() { return List.of(); }
    @Override public boolean supportsDisplaySwitch() { return false; }
    @Override public boolean supportsRemoteResize() { return false; }
    @Override public boolean selectAppleDisplay(Long id) { return false; }
    @Override public boolean requestDesktopResize(int width, int height) { return false; }

    @Override boolean inputOpen() { return live && !closing && nativeHandle != 0; }

    @Override void writerWake() { RdpNativeBridge.nativeWake(nativeHandle); }

    @Override void pointerChanged(int x, int y) {
        Geometry at = geometry;
        sink.onPointerMoved(x, y, at.width(), at.height());
    }

    @Override void inputAccepted(FramePipelineProgress.InputKind kind) {
        if (kind != FramePipelineProgress.InputKind.NONE) pipeline.recordMeaningfulInputAccepted(kind, pipeline.nowNs());
    }

    @Override void inputCongested() {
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
