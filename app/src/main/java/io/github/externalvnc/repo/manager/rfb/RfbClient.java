package io.github.externalvnc.repo.manager.rfb;

import io.github.externalvnc.common.AuthMode;
import io.github.externalvnc.common.BusinessException;
import io.github.externalvnc.common.BusinessException.Code;
import io.github.externalvnc.common.ConnectionHealth;
import io.github.externalvnc.common.DesktopEvents;
import io.github.externalvnc.common.EncodingCapabilities;
import io.github.externalvnc.common.EncodingMode;
import io.github.externalvnc.common.EndpointFamily;
import io.github.externalvnc.common.FrameMetadata;
import io.github.externalvnc.common.FramePipelineProgress;
import io.github.externalvnc.common.FramePipelineProgress.InputKind;
import io.github.externalvnc.common.FrameRate;
import io.github.externalvnc.common.FrameRefreshState;
import io.github.externalvnc.common.FrameRegion;
import io.github.externalvnc.common.InputResult;
import io.github.externalvnc.common.LogLevel;
import io.github.externalvnc.common.RefreshReason;
import io.github.externalvnc.common.RemoteDisplay;
import io.github.externalvnc.common.SessionMetrics;
import io.github.externalvnc.common.TrafficControlMode;
import io.github.externalvnc.common.TransportProgress;
import io.github.externalvnc.repo.RemoteConnection;
import io.github.externalvnc.repo.manager.rfb.OutboundScheduler.Kind;
import io.github.externalvnc.repo.manager.rfb.OutboundScheduler.Work;
import io.github.externalvnc.repo.manager.rfb.codec.DecodeContext;
import io.github.externalvnc.repo.manager.rfb.codec.DecodeEffect;
import io.github.externalvnc.repo.manager.rfb.codec.DecodeException;
import io.github.externalvnc.repo.manager.rfb.codec.DecodeResult;
import io.github.externalvnc.repo.manager.rfb.codec.EncodingId;
import io.github.externalvnc.repo.manager.rfb.codec.EncodingRegistry;
import io.github.externalvnc.repo.manager.rfb.codec.PixelFormat;
import io.github.externalvnc.repo.manager.rfb.codec.PixelReader;
import io.github.externalvnc.repo.manager.rfb.quality.EncodingNegotiator;
import io.github.externalvnc.repo.manager.rfb.quality.EncodingSwitchCoordinator;
import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.net.Inet6Address;
import java.net.Socket;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Minimal pure-Java open-source RFB/VNC client (RFC 6143).
 * Security: VncAuth/None/Apple DH (type 30). Encodings: delegated via EncodingRegistry.
 * No TLS or session-wide encryption; use a trusted encrypted tunnel.
 */
public final class RfbClient implements RemoteConnection {
    private static final int MAX_PIXELS = FramebufferState.MAX_PIXELS;
    private final String host;
    private volatile String username, password;
    private final AuthMode authMode;
    private final int port;
    private final DesktopEvents listener;
    private final TcpDialer dialer;
    private final SessionMetrics metrics;
    private final FramePipelineProgress pipeline;
    private final SocketProgress progress;
    private final Object writeLock = new Object();
    private final AtomicBoolean active = new AtomicBoolean();
    private final AtomicBoolean ready = new AtomicBoolean();
    private final AtomicBoolean closed = new AtomicBoolean();
    private final AtomicBoolean backlogScheduled = new AtomicBoolean();
    private final AtomicBoolean pendingLocalSnapshot = new AtomicBoolean();
    private static final ScheduledThreadPoolExecutor timers = new ScheduledThreadPoolExecutor(1, task -> {
        Thread thread = new Thread(task, "rfb-timers");
        thread.setDaemon(true);
        return thread;
    });
    static {
        timers.setRemoveOnCancelPolicy(true);
    }
    private final Set<Integer> keysDown = new LinkedHashSet<>(); // Accepted, including queued keys.
    private final Set<Integer> wireKeys = new LinkedHashSet<>(); // Writer only.
    private final ExecutorService writer = Executors.newSingleThreadExecutor(task -> {
        Thread thread = new Thread(task, "rfb-outbound");
        thread.setDaemon(true);
        return thread;
    });
    private final OutboundScheduler outbound;
    private final Object terminationLock = new Object();
    private final Object messageBoundaryLock = new Object();
    private boolean inMessage;
    private volatile boolean closing, writingInput, wireHeld;
    private volatile long lastInteraction, lastProtocol, messageSince, waitingForSeedSince, lastPixel;
    private final TransportHealthWatchdog health = new TransportHealthWatchdog();
    private volatile ConnectionHealth healthState = ConnectionHealth.HEALTHY;
    private volatile ScheduledFuture<?> authDeadline, watchdog;
    private int wireButtons;
    private volatile ScheduledFuture<?> closeDeadline;
    private volatile BusinessException requestedFailure;
    private volatile BusinessException failure;
    private volatile DataOutputStream output;
    private volatile int width, height, cursorX, cursorY;
    private volatile FrameSize frameSize;
    private volatile int pointerViewX, pointerViewY, pointerViewW, pointerViewH;
    private float motionRemainderX, motionRemainderY;
    private volatile int targetFps = 30;
    private volatile boolean fastColor = true;
    private volatile EncodingMode encodingMode = EncodingMode.AUTO;
    private volatile EncodingCapabilities encodingCapabilities;
    private volatile boolean extendedDesktopSize;
    private volatile boolean appleServer;
    private volatile boolean appleDisplayInfo2Seen;
    private volatile boolean appleDisplayList;
    private long appleActiveDisplayId = -1;
    private volatile List<RemoteDisplay> remoteDisplays = java.util.Collections.emptyList();
    private volatile int primaryScreenId;
    private volatile int buttonMask;
    private final FramebufferState framebuffer = new FramebufferState();
    private final EncodingRegistry encodings = new EncodingRegistry();
    private PixelFormat pixelFormat = PixelFormat.RGB565_LE;
    private DecodeContext decodeContext;
    private int framebufferUpdates;
    private long layoutGeneration;
    private final FramebufferRequestCoordinator requests = new FramebufferRequestCoordinator(
            timers, () -> enqueueOutbound(this::sendNextRequest), System::nanoTime);
    private volatile long lastRefreshWireFlushedAtNs;
    private volatile long lastRefreshPipelineFlushedAtNs;
    private volatile FrameRefreshState refreshState = FrameRefreshState.CURRENT;
    private volatile ApplePushController applePush = new ApplePushController(false);
    private final AtomicBoolean pixelsSincePushSwitch = new AtomicBoolean();
    private final AtomicBoolean rectOutsideRegionSincePushSwitch = new AtomicBoolean();
    private final EncodingSwitchCoordinator encodingSwitch = new EncodingSwitchCoordinator();

    private record FrameSize(int width, int height) { }

    public RfbClient(String host, int port, String username, String password,
                     AuthMode authMode, DesktopEvents listener) {
        this(host, port, username, password, authMode, listener, new TcpDialer(null));
    }

    RfbClient(String host, int port, String username, String password,
              AuthMode authMode, DesktopEvents listener, TcpDialer dialer) {
        this.host = host;
        this.port = port;
        this.username = username == null || authMode == AuthMode.VNC_PASSWORD ? "" : username.trim();
        this.password = password == null ? "" : password;
        this.authMode = authMode;
        this.listener = listener;
        this.dialer = dialer;
        SessionMetrics provided = listener.metrics();
        metrics = provided == null ? new SessionMetrics(System::nanoTime) : provided;
        FramePipelineProgress providedPipeline = listener.pipelineProgress();
        pipeline = providedPipeline == null ? new FramePipelineProgress(0L, System::nanoTime) : providedPipeline;
        progress = new SocketProgress(metrics, System::nanoTime);
        outbound = new OutboundScheduler(writer, this::sendWork, metrics, pipeline, System::nanoTime);
    }

    @Override public void runBlocking() {
        if (closed.get()) return;
        if (!active.compareAndSet(false, true)) return;
        if (closed.get()) { active.set(false); return; }
        try {
            long started = System.nanoTime();
            Socket connection = dialer.connect(host, port);
            if (closed.get()) return;
            EndpointFamily family = connection.getInetAddress() instanceof Inet6Address
                    ? EndpointFamily.IPV6 : EndpointFamily.IPV4;
            listener.onDiagnostic(LogLevel.DEBUG, "TCP connected family=" + family
                    + " elapsedMs=" + TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started));
            listener.onTcpConnected(family);
            connection.setTcpNoDelay(true);
            connection.setKeepAlive(true);
            connection.setSoTimeout(15000); // Avoid hanging forever during authentication.
            DataInputStream in = new DataInputStream(new BufferedInputStream(progress.input(connection.getInputStream()), 65536));
            output = new DataOutputStream(new BufferedOutputStream(progress.output(connection.getOutputStream()), 65536));
            synchronized (terminationLock) {
                if (closed.get()) return;
                authDeadline = timers.schedule(() -> {
                    if (!ready.get()) finish(new BusinessException(Code.CONNECTION_FAILED,
                            new java.net.SocketTimeoutException("Authentication deadline")));
                }, 15, TimeUnit.SECONDS);
            }
            negotiate(in);
            username = password = "";
            authDeadline.cancel(false);
            if (!ready.get()) return;
            connection.setSoTimeout(0);
            lastProtocol = System.nanoTime();
            pipeline.setServerPush(appleServer);
            pipeline.recordSocketState(progress.lastRead, progress.lastWrite,
                    progress.readingSince, progress.writingSince);
            pipeline.recordProtocolMessageCompleted(lastProtocol, false);
            requests.start(appleServer);
            synchronized (terminationLock) {
                if (!closed.get())
                    watchdog = timers.scheduleWithFixedDelay(this::checkHealth, 1, 1, TimeUnit.SECONDS);
            }
            while (active.get()) {
                int kind = in.readUnsignedByte();
                synchronized (messageBoundaryLock) {
                    inMessage = true;
                }
                long decodeStart = System.nanoTime();
                messageSince = decodeStart;
                long firstByteNs = requests.beginMessage(kind == 0, progress.lastRead);
                boolean hadPixels = false;
                switch (kind) {
                    case 0:
                        UpdateOutcome outcome = readFramebufferUpdate(in, firstByteNs, decodeStart);
                        hadPixels = outcome.hadPixels();
                        if (outcome.needsResizeRefresh())
                            requests.offer(RefreshReason.DESKTOP_RESIZE, framebuffer.generation());
                        break;
                    case 1: // SetColorMapEntries
                        in.readUnsignedByte();
                        in.readUnsignedShort();
                        skip(in, in.readUnsignedShort() * 6);
                        break;
                    case 2: // Bell
                        break;
                    case 3: // ServerCutText
                        skip(in, 3);
                        int len = in.readInt();
                        if (len < 0 || len > 1048576) throw protocolError("Invalid clipboard length");
                        skip(in, len);
                        break;
                    case 4: // Apple ServerAck (no payload)
                    case 7: // Apple NOP (no payload)
                        if (!appleServer) throw protocolError("Unsupported RFB message " + kind);
                        break;
                    case 0x51: // Apple DisplayInfo2 server message
                        if (!appleServer) throw protocolError("Unexpected Apple display message");
                        if (readAppleDisplayInfo2(in, 0, 0))
                            requests.offer(RefreshReason.DESKTOP_RESIZE, framebuffer.generation());
                        break;
                    case 0x14: // Apple StateChange: [pad][payloadSize:u16][flags:u16][status:u16]...
                        if (!appleServer) throw protocolError("Unexpected Apple state message");
                        in.readUnsignedByte();
                        int size = in.readUnsignedShort();
                        if (size > 4096) throw protocolError("Invalid Apple state length");
                        if (size >= 4) {
                            int flags = in.readUnsignedShort(), state = in.readUnsignedShort();
                            skip(in, size - 4);
                            listener.onDiagnostic(LogLevel.DEBUG, "Apple session state=" + state + " flags=" + flags);
                            if (state == 4) requests.offer(RefreshReason.APPLE_REARM, framebuffer.generation()); // Tickle after the screen goes idle.
                            if (state == 6) requests.offer(RefreshReason.SUBSCRIPTION_REBIND, framebuffer.generation());
                        } else skip(in, size);
                        break;
                    default: throw protocolError("Unsupported RFB message " + kind);
                }
                lastProtocol = System.nanoTime();
                messageSince = 0;
                pipeline.recordSocketState(progress.lastRead, progress.lastWrite,
                        progress.readingSince, progress.writingSince);
                pipeline.recordProtocolMessageCompleted(pipeline.nowNs(), kind == 0);
                requests.endMessage(kind == 0, hadPixels);
                synchronized (messageBoundaryLock) {
                    inMessage = false;
                    flushPendingEncodingSwitchIfReadyLocked();
                }
            }
        } catch (BusinessException error) {
            finish(error);
        } catch (IOException error) {
            finish(new BusinessException(Code.CONNECTION_FAILED, error));
        } catch (Exception error) {
            finish(new BusinessException(Code.INTERNAL_ERROR, error));
        } finally {
            close();
            encodings.close();
            if (failure != null) listener.onError(failure);
            listener.onHealthChanged(ConnectionHealth.DISCONNECTED);
            listener.onDisconnected();
        }
    }

    private void negotiate(DataInputStream in) throws Exception {
        RfbHandshake.Result hs = RfbHandshake.execute(
                in, output, writeLock, authMode, username, password, listener);
        appleServer = hs.appleServer();
        pixelFormat = PixelFormat.forFastColor(fastColor);
        RectangleDecodeDispatcher.registerDecoders(encodings, appleServer, listener, metrics);
        decodeContext = RectangleDecodeDispatcher.createContext(
                pixelFormat, framebuffer, appleServer, pipeline);
        resize(hs.width(), hs.height());
        setPixelFormat();
        setEncodings();
        if (hs.securityType() == 30) {
            // macOS defaults third-party viewers to observe-only. SetMode requests
            // input control; without this message mouse/keyboard events are ignored.
            synchronized (writeLock) {
                output.write(new byte[]{10, 0, 0, 1});
                output.flush();
            }
            listener.onDiagnostic(LogLevel.DEBUG, "Apple SetMode control request sent (0a 00 00 01)");
        }
        if (closed.get()) return;
        ready.set(true);
        if (closed.get()) { ready.set(false); return; }
        applePush = new ApplePushController(appleServer);
        listener.onNegotiated(hs.selectedMode(), fastColor, appleServer);
        listener.onApplePushStatusChanged(applePush.status(width, height));
        listener.onEncodingCapabilities(encodingCapabilities);
        listener.onDiagnostic(LogLevel.INFO, "ServerInit desktop=" + width + "x" + height + " (connected)");
        listener.onConnected(hs.desktopName(), width, height);
        listener.onPointerMoved(cursorX, cursorY, width, height);
    }

    private void setPixelFormat() throws IOException {
        synchronized (writeLock) {
            pixelFormat.writeSetPixelFormat(output);
            output.flush();
        }
        listener.onDiagnostic(LogLevel.DEBUG, "Requested pixel format: "
                + (fastColor ? "16bpp RGB565 fast" : "32bpp RGB888 full color"));
    }

    /** Set before runBlocking(); changing the wire format during a session is unsafe. */
    @Override public void setFastColor(boolean enabled) {
        if (ready.get()) throw new IllegalStateException("Pixel format can only change before connect");
        fastColor = enabled;
    }

    /** Set before runBlocking(); encoding strategy takes effect at connection setup. */
    @Override public void setEncodingMode(EncodingMode mode) {
        if (ready.get()) throw new IllegalStateException("Encoding mode can only change before connect");
        encodingMode = mode == null ? EncodingMode.AUTO : mode;
    }

    public EncodingCapabilities getEncodingCapabilities() { return encodingCapabilities; }

    private void setEncodings() throws IOException {
        synchronized (writeLock) {
            encodingCapabilities = EncodingNegotiator.negotiate(
                    output, encodingMode, appleServer, pixelFormat, encodings);
        }
        listener.onDiagnostic(LogLevel.DEBUG, "CODEC",
                "SetEncodings protocol=" + (appleServer ? "AppleARD" : "StandardRFB")
                        + " configured=" + encodingCapabilities.configuredMode()
                        + " effective=" + encodingCapabilities.effectiveMode()
                        + " advertised=" + encodingCapabilities.advertised()
                        + " baseFormat=" + encodingCapabilities.basePixelFormat());
        if (encodingCapabilities.advertisedPixelEncodings().contains(EncodingId.ARD_MVS)) {
            listener.onDiagnostic(LogLevel.INFO, "MVS",
                    "MVS negotiated configured=" + encodingCapabilities.configuredMode()
                            + " effective=" + encodingCapabilities.effectiveMode());
        }
    }

    private FrameSize requestUpdate(boolean incremental) throws IOException {
        synchronized (writeLock) {
            FrameSize size = frameSize;
            output.writeByte(3); output.writeByte(incremental ? 1 : 0);
            output.writeShort(0); output.writeShort(0);
            output.writeShort(size.width); output.writeShort(size.height);
            if (appleServer && !incremental) writeAppleSubscription(size);
            output.flush();
            metrics.requested(!incremental);
            return size;
        }
    }

    /** Apple AutoFBUpdate (0x09), delegated to ApplePushController (default: enabled=1, interval=0, full rect). */
    private void writeAppleSubscription(FrameSize size) throws IOException {
        applePush.writeSubscription(output, size.width, size.height);
    }

    private boolean enqueueApplePushTransition(long token, String logAction) {
        io.github.externalvnc.common.TrafficControlMode.ApplePushStatus queuedStatus =
                applePush.status(width, height);
        listener.onApplePushStatusChanged(queuedStatus);
        listener.onDiagnostic(LogLevel.INFO, "APPLE_PUSH",
                "action=" + logAction + " phase=" + queuedStatus.phase()
                        + " token=" + token + " detail=" + queuedStatus.detail());
        boolean queued = enqueueOutbound(() -> {
            boolean markedSent = false;
            synchronized (writeLock) {
                if (applePush.writeForToken(token, output, frameSize.width, frameSize.height)) {
                    output.flush();
                    markedSent = applePush.markSent(token, System.nanoTime());
                }
            }
            if (markedSent) {
                requests.setApplePushActive(applePush.shouldUseServerPush());
                pipeline.recordAppleSubscribeSent(pipeline.nowNs());
                TrafficControlMode.ApplePushStatus flushedStatus = applePush.status(width, height);
                listener.onApplePushStatusChanged(flushedStatus);
                listener.onDiagnostic(LogLevel.INFO, "APPLE_PUSH",
                        "action=" + logAction + "_FLUSHED phase=" + flushedStatus.phase()
                                + " mode=" + flushedStatus.mode()
                                + " intervalMs=" + flushedStatus.intervalMs()
                                + " regionRestricted=" + flushedStatus.regionRestricted());
            }
        });
        if (!queued) {
            applePush.onEnqueueFailed(token, "outbound_rejected");
            listener.onApplePushStatusChanged(applePush.status(width, height));
            listener.onDiagnostic(LogLevel.WARN, "APPLE_PUSH",
                    "action=" + logAction + "_ENQUEUE_REJECTED token=" + token);
        }
        return queued;
    }

    @Override public boolean requestApplePushThrottle(int intervalMs, boolean experimentalAuthorized,
                                                      long baselineBps, double baselineFps) {
        if (!ready.get() || closing || !appleServer) return false;
        if (!applePush.requestThrottledPush(intervalMs, experimentalAuthorized,
                baselineBps, baselineFps, System.nanoTime())) {
            return false;
        }
        pixelsSincePushSwitch.set(false);
        rectOutsideRegionSincePushSwitch.set(false);
        return enqueueApplePushTransition(applePush.activeTransitionToken(), "THROTTLE");
    }

    @Override public boolean requestAppleRequestPaced(boolean experimentalAuthorized,
                                                      long baselineBps, double baselineFps) {
        if (!ready.get() || closing || !appleServer) return false;
        if (!applePush.requestRequestPaced(experimentalAuthorized,
                baselineBps, baselineFps, System.nanoTime())) {
            return false;
        }
        pixelsSincePushSwitch.set(false);
        rectOutsideRegionSincePushSwitch.set(false);
        return enqueueApplePushTransition(applePush.activeTransitionToken(), "REQUEST_PACED");
    }

    @Override public boolean requestAppleRegionSubscription(int x, int y, int w, int h,
                                                            boolean experimentalAuthorized,
                                                            long baselineBps, double baselineFps) {
        if (!ready.get() || closing || !appleServer) return false;
        if (!applePush.requestRegionRestriction(x, y, w, h, width, height,
                experimentalAuthorized, baselineBps, baselineFps, System.nanoTime())) {
            return false;
        }
        pixelsSincePushSwitch.set(false);
        rectOutsideRegionSincePushSwitch.set(false);
        return enqueueApplePushTransition(applePush.activeTransitionToken(), "REGION");
    }

    @Override public boolean rollbackApplePush(String reason) {
        if (!appleServer) return false;
        boolean needsWireRestore = applePush.rollbackToDefault(reason, System.nanoTime());
        if (!needsWireRestore) {
            listener.onApplePushStatusChanged(applePush.status(width, height));
            return false;
        }
        if (ready.get() && !closing) {
            return enqueueApplePushTransition(applePush.activeTransitionToken(), "ROLLBACK_TO_DEFAULT");
        }
        listener.onApplePushStatusChanged(applePush.status(width, height));
        return true;
    }

    @Override public io.github.externalvnc.common.TrafficControlMode.ApplePushStatus evaluateApplePushVerification(
            long observedBps, double observedFps) {
        int inferredFrames = observedFps >= ApplePushController.MIN_COMPARABLE_OBSERVED_FPS
                ? Math.max(ApplePushController.MIN_COMPARABLE_WINDOW_FRAMES, (int) Math.round(observedFps * 2.0))
                : (int) Math.floor(Math.max(0.0, observedFps) * 2.0);
        return evaluateApplePushVerification(observedBps, observedFps, inferredFrames);
    }

    @Override public io.github.externalvnc.common.TrafficControlMode.ApplePushStatus evaluateApplePushVerification(
            long observedBps, double observedFps, int receivedFrames) {
        ApplePushController.VerifyOutcome outcome = applePush.evaluateVerification(
                observedBps, observedFps, receivedFrames,
                pixelsSincePushSwitch.get(),
                rectOutsideRegionSincePushSwitch.get(),
                System.nanoTime());
        io.github.externalvnc.common.TrafficControlMode.ApplePushStatus status = applePush.status(width, height);
        if (outcome == ApplePushController.VerifyOutcome.EFFECTIVE) {
            listener.onApplePushStatusChanged(status);
            listener.onDiagnostic(LogLevel.INFO, "APPLE_PUSH",
                    "action=VERIFY_EFFECTIVE mode=" + status.mode() + " caps=" + status.capabilities());
        } else if (outcome == ApplePushController.VerifyOutcome.ROLLED_BACK
                || outcome == ApplePushController.VerifyOutcome.INCONCLUSIVE) {
            if (status.phase() == io.github.externalvnc.common.TrafficControlMode.VerificationPhase.ROLLING_BACK
                    && ready.get() && !closing) {
                enqueueApplePushTransition(applePush.activeTransitionToken(),
                        outcome == ApplePushController.VerifyOutcome.INCONCLUSIVE
                                ? "VERIFY_INCONCLUSIVE_ROLLBACK" : "VERIFY_ROLLED_BACK");
            } else {
                listener.onApplePushStatusChanged(status);
            }
        }
        return applePush.status(width, height);
    }

    @Override public io.github.externalvnc.common.TrafficControlMode.ApplePushStatus applePushStatus() {
        return applePush.status(width, height);
    }

    @Override public boolean requestRuntimeEncodingSwitch(EncodingMode target,
                                                          boolean experimentalAuthorized,
                                                          long switchToken) {
        if (!ready.get() || closing || encodingCapabilities == null || target == null) return false;
        int[] nextArr = io.github.externalvnc.repo.manager.rfb.quality.EncodingPolicy.buildEncodings(
                target, appleServer, encodings);
        List<Integer> nextList = new ArrayList<>(nextArr.length);
        for (int id : nextArr) nextList.add(id);
        var plan = encodingSwitch.requestSwitch(
                encodingCapabilities.effectiveMode(),
                target,
                encodingCapabilities.advertised(),
                nextList,
                appleServer,
                experimentalAuthorized,
                switchToken,
                System.nanoTime());
        if (plan == null) return false;
        listener.onDiagnostic(LogLevel.INFO, "ENCODING_SWITCH",
                "action=REQUESTED gen=" + plan.switchGeneration() + " token=" + switchToken
                        + " from=" + plan.priorMode() + " to=" + plan.targetMode()
                        + " primary=" + EncodingId.name(plan.targetPrimaryEncodingId()));
        synchronized (messageBoundaryLock) {
            if (!inMessage) {
                flushPendingEncodingSwitchIfReadyLocked();
            }
        }
        return true;
    }

    private void flushPendingEncodingSwitchIfReadyLocked() {
        long now = System.nanoTime();
        var plan = encodingSwitch.takeReadyForBoundaryFlush(now);
        if (plan == null) return;
        EncodingCapabilities currentCaps = encodingCapabilities;
        if (currentCaps == null) {
            encodingSwitch.cancelDetailed("no_capabilities",
                    io.github.externalvnc.common.EncodingSwitchEvent.Reason.CANCELLED_PREEMPT);
            emitEncodingSwitchEvent();
            return;
        }
        // Mark requested target without mutating advertised/effectiveMode before wire flush (FR-02).
        // Never resets Zlib/ZRLE Inflater or MVS cache/baseline (UT-33).
        encodingCapabilities = currentCaps.withRuntimeSwitchRequested(plan.targetMode());
        listener.onEncodingCapabilities(encodingCapabilities);
        int[] wireIds = toIntArray(plan.targetAdvertised());
        boolean queued = enqueueOutbound(() -> {
            long sendStart = System.nanoTime();
            // RT-08: Re-verify switch token/state on Writer thread BEFORE writing on wire!
            if (!encodingSwitch.beginSending(plan.switchGeneration(), sendStart)) {
                return;
            }
            boolean flushed;
            try {
                synchronized (writeLock) {
                    EncodingCapabilities beforeWrite = encodingCapabilities;
                    if (beforeWrite != null) {
                        encodingCapabilities = beforeWrite.withRuntimeSwitchFlushed(
                                plan.targetMode(), plan.targetAdvertised());
                    }
                    EncodingNegotiator.writeSetEncodings(output, wireIds);
                }
                flushed = encodingSwitch.markFlushed(plan.switchGeneration(), System.nanoTime());
            } catch (IOException error) {
                encodingSwitch.onSendFailed(plan.switchGeneration(), System.nanoTime());
                emitEncodingSwitchEvent();
                throw error;
            }
            listener.onEncodingCapabilities(encodingCapabilities);
            if (flushed) {
                var snap = encodingSwitch.snapshot();
                if (snap.state() == EncodingSwitchCoordinator.State.EFFECTIVE) {
                    commitEffectiveEncodingSwitch(snap, -1L, -1L);
                } else {
                    requests.offer(RefreshReason.SUBSCRIPTION_REBIND, framebuffer.generation());
                    listener.onDiagnostic(LogLevel.INFO, "ENCODING_SWITCH",
                            "action=FLUSHED gen=" + plan.switchGeneration()
                                    + " target=" + plan.targetMode() + " advertised=" + plan.targetAdvertised());
                    emitEncodingSwitchEvent();
                }
            }
        });
        if (!queued) {
            // RT-07: Immediately terminate switch and notify Service so verifyingAction never sticks!
            encodingSwitch.onEnqueueFailed(plan.switchGeneration(), System.nanoTime());
            encodingCapabilities = currentCaps.withRuntimeSwitchRolledBack(
                    plan.priorMode(), plan.priorAdvertised());
            listener.onEncodingCapabilities(encodingCapabilities);
            listener.onDiagnostic(LogLevel.WARN, "ENCODING_SWITCH",
                    "action=SEND_REJECTED gen=" + plan.switchGeneration() + " reason=outbound_rejected");
            emitEncodingSwitchEvent();
        }
    }

    @Override public void notifyFrameAppliedForEncodingSwitch(long generation, long sequence) {
        if (!ready.get() || closing) return;
        if (encodingSwitch.onFrameApplied(generation, sequence)) {
            commitEffectiveEncodingSwitch(encodingSwitch.snapshot(), generation, sequence);
        }
    }

    private void commitEffectiveEncodingSwitch(EncodingSwitchCoordinator.Snapshot snap,
                                               long generation, long sequence) {
        encodingMode = snap.targetMode();
        EncodingCapabilities caps = encodingCapabilities;
        if (caps != null) {
            encodingCapabilities = caps.withRuntimeSwitchCommitted(snap.targetPrimaryEncodingId());
            listener.onEncodingCapabilities(encodingCapabilities);
        }
        listener.onDiagnostic(LogLevel.INFO, "ENCODING_SWITCH",
                "action=EFFECTIVE gen=" + snap.switchGeneration() + " target=" + snap.targetMode()
                        + " verified=" + EncodingId.name(snap.targetPrimaryEncodingId())
                        + " frameGen=" + generation + " frameSeq=" + sequence);
        emitEncodingSwitchEvent();
    }

    @Override public void cancelRuntimeEncodingSwitch(String reason) {
        var cancelled = encodingSwitch.cancelDetailed(reason,
                io.github.externalvnc.common.EncodingSwitchEvent.Reason.CANCELLED_PREEMPT);
        if (cancelled == null || cancelled.plan() == null) return;
        var plan = cancelled.plan();
        EncodingCapabilities caps = encodingCapabilities;
        if (caps != null) {
            encodingCapabilities = caps.withRuntimeSwitchRolledBack(plan.priorMode(), plan.priorAdvertised());
            listener.onEncodingCapabilities(encodingCapabilities);
        }
        // Only send rollback SetEncodings if target SetEncodings was actually written on the wire!
        if (cancelled.wireWasSent() && ready.get() && !closing) {
            int[] priorIds = toIntArray(plan.priorAdvertised());
            enqueueOutbound(() -> {
                synchronized (writeLock) {
                    EncodingNegotiator.writeSetEncodings(output, priorIds);
                }
            });
        }
        listener.onDiagnostic(LogLevel.INFO, "ENCODING_SWITCH",
                "action=CANCELLED gen=" + plan.switchGeneration()
                        + " wireSent=" + cancelled.wireWasSent() + " reason=" + reason);
        emitEncodingSwitchEvent();
    }

    private static int[] toIntArray(List<Integer> list) {
        int[] out = new int[list.size()];
        for (int i = 0; i < list.size(); i++) out[i] = list.get(i);
        return out;
    }

    private void checkEncodingSwitchTimeout(long now) {
        var outcome = encodingSwitch.checkTimeout(now);
        if (outcome == io.github.externalvnc.repo.manager.rfb.quality.EncodingSwitchCoordinator.TimeoutOutcome.NONE) {
            return;
        }
        var plan = encodingSwitch.rollbackPlan();
        if (plan == null) return;
        if (outcome == io.github.externalvnc.repo.manager.rfb.quality.EncodingSwitchCoordinator.TimeoutOutcome.FAILED_BEFORE_WIRE
                || outcome == io.github.externalvnc.repo.manager.rfb.quality.EncodingSwitchCoordinator.TimeoutOutcome.ROLLBACK_TIMED_OUT) {
            EncodingCapabilities caps = encodingCapabilities;
            if (caps != null) {
                encodingCapabilities = caps.withRuntimeSwitchRolledBack(plan.priorMode(), plan.priorAdvertised());
                listener.onEncodingCapabilities(encodingCapabilities);
            }
            var snap = encodingSwitch.snapshot();
            listener.onDiagnostic(LogLevel.WARN, "ENCODING_SWITCH",
                    "action=TIMEOUT_FAILED gen=" + plan.switchGeneration() + " reason=" + snap.reason());
            emitEncodingSwitchEvent();
            return;
        }
        boolean serverIgnored = outcome
                == io.github.externalvnc.repo.manager.rfb.quality.EncodingSwitchCoordinator.TimeoutOutcome.ROLLBACK_SERVER_IGNORED;
        EncodingCapabilities caps = encodingCapabilities;
        if (caps != null) {
            encodingCapabilities = caps.withRuntimeSwitchRolledBack(plan.priorMode(), plan.priorAdvertised());
            listener.onEncodingCapabilities(encodingCapabilities);
        }
        long switchGen = plan.switchGeneration();
        boolean rollbackQueued = false;
        if (ready.get() && !closing) {
            int[] priorIds = toIntArray(plan.priorAdvertised());
            rollbackQueued = enqueueOutbound(() -> {
                if (!encodingSwitch.beginRollbackSend(switchGen)) return;
                synchronized (writeLock) {
                    EncodingNegotiator.writeSetEncodings(output, priorIds);
                }
                if (!serverIgnored) {
                    requests.offer(RefreshReason.SUBSCRIPTION_REBIND, framebuffer.generation());
                }
                if (encodingSwitch.markRollbackFlushed(switchGen, System.nanoTime(), false)) {
                    emitEncodingSwitchEvent();
                }
            });
        }
        if (!rollbackQueued) {
            String failReason = serverIgnored ? "server_ignored_set_encodings" : "verify_timeout";
            encodingSwitch.completeRollback(failReason);
            emitEncodingSwitchEvent();
        }
        listener.onDiagnostic(LogLevel.WARN, "ENCODING_SWITCH",
                "action=ROLLED_BACK gen=" + plan.switchGeneration() + " serverIgnored=" + serverIgnored
                        + " reason=" + encodingSwitch.snapshot().reason());
    }

    private void emitEncodingSwitchEvent() {
        io.github.externalvnc.common.EncodingSwitchEvent ev = encodingSwitch.toEvent();
        listener.onEncodingSwitchEvent(ev);
        listener.onEncodingSwitchState(ev.switchToken(), ev.switchGeneration(), ev.phase().name(),
                ev.effective(), ev.serverIgnored(), ev.reason().name());
    }

    private void sendNextRequest() throws IOException {
        FramebufferRequestCoordinator.Request request = requests.take();
        if (request == null) return;
        RefreshReason reason = request.reason();
        if (reason == RefreshReason.APPLE_REARM) {
            synchronized (writeLock) {
                writeAppleSubscription(frameSize);
                output.flush();
            }
            long flushedAt = System.nanoTime();
            pipeline.recordAppleSubscribeSent(flushedAt);
            listener.onDiagnostic(LogLevel.DEBUG, "APPLE_PUSH", "action=REARM_SENT");
            requests.sent(request, flushedAt);
            return;
        } else {
            boolean full = reason != RefreshReason.INCREMENTAL;
            long priorProgress = Math.max(progress.lastRead, lastProtocol);
            if (full && reason != RefreshReason.INITIAL_SYNC) setRefreshState(FrameRefreshState.REFRESHING);
            FrameSize size = requestUpdate(!full);
            long wireFlushedAt = System.nanoTime();
            long pipelineFlushedAt = pipeline.nowNs();
            if (full) {
                pipeline.recordRefreshSent(pipelineFlushedAt);
                if (appleServer) {
                    pipeline.recordAppleSubscribeSent(pipelineFlushedAt);
                    listener.onDiagnostic(LogLevel.INFO, "APPLE_PUSH",
                            "action=RESUBSCRIBE_SENT reason=" + reason + " size=" + size.width + "x" + size.height);
                }
                lastRefreshWireFlushedAtNs = wireFlushedAt;
                lastRefreshPipelineFlushedAtNs = pipelineFlushedAt;
            }
            if (request.healthProbe() || request.manual() || (full && waitingForSeedSince != 0))
                health.flushedProbe(wireFlushedAt, priorProgress);
            if (full) {
                listener.onDiagnostic(LogLevel.DEBUG, "FRAME_SYNC", "Full frame request sent reason=" + reason
                        + " size=" + size.width + "x" + size.height + " applePush=" + appleServer);
            }
            requests.sent(request, wireFlushedAt);
            if (full) listener.onRecoveryRefreshSent(request.generation(), reason, pipelineFlushedAt, appleServer);
        }
    }

    private void checkHealth() {
        if (!ready.get() || closing) return;
        long now = System.nanoTime();
        pipeline.recordSocketState(progress.lastRead, progress.lastWrite,
                progress.readingSince, progress.writingSince);
        var snapshot = new TransportHealthWatchdog.Progress(progress.lastRead, lastProtocol,
                progress.readingSince, progress.writingSince, messageSince, lastInteraction, waitingForSeedSince);
        listener.onTransportProgress(new TransportProgress(age(now, snapshot.read()), age(now, snapshot.protocol()),
                age(now, lastPixel), age(now, snapshot.messageSince()), age(now, snapshot.readingSince()),
                age(now, snapshot.writingSince())));
        boolean activeLargeMessage = messageSince > 0L
                && (progress.readingSince == 0L || now - Math.max(progress.lastRead, progress.readingSince) < 15_000_000_000L);
        var intentBefore = requests.intentSnapshot();
        if (requests.checkTimeout(now, activeLargeMessage)) {
            listener.onDiagnostic(LogLevel.WARN, "FRAME_RECOVERY",
                    "Remote refresh timed out reason=" + intentBefore.reason());
            long timedOutAt = intentBefore.flushedAtNs() == lastRefreshWireFlushedAtNs
                    ? lastRefreshPipelineFlushedAtNs : intentBefore.flushedAtNs();
            listener.onRecoveryRefreshTimedOut(intentBefore.generation(), intentBefore.reason(), timedOutAt);
        }
        checkEncodingSwitchTimeout(now);
        TransportHealthWatchdog.Decision next = health.check(now, snapshot);
        if (next.requestProbe()) requests.offer(RefreshReason.HEALTH_PROBE, framebuffer.generation());
        else requests.clearHealthIntent();
        if (healthState != next.health()) {
            healthState = next.health();
            listener.onHealthChanged(healthState);
        }
        if (next.health() == ConnectionHealth.STALLED) {
            setRefreshState(FrameRefreshState.STALLED);
            finish(new BusinessException(Code.TRANSPORT_STALLED));
        }
    }

    private static long age(long now, long timestamp) {
        return timestamp == 0 ? -1 : Math.max(0, TimeUnit.NANOSECONDS.toMillis(now - timestamp));
    }

    private void setRefreshState(FrameRefreshState next) {
        if (refreshState == next) return;
        refreshState = next;
        listener.onFrameRefreshState(next);
    }

    @Override public void setTargetFps(int fps) {
        targetFps = FrameRate.normalize(fps);
        requests.setFps(targetFps);
        listener.onDiagnostic(LogLevel.DEBUG, "Target FPS=" + targetFps);
    }

    public int getTargetFps() { return targetFps; }
    @Override public int getFramebufferWidth() { return width; }
    @Override public int getFramebufferHeight() { return height; }
    @Override public int getInteractionWidth() { return width == 0 ? 0 : clampPointerX(width - 1) - clampPointerX(0) + 1; }
    @Override public int getInteractionHeight() { return height == 0 ? 0 : clampPointerY(height - 1) - clampPointerY(0) + 1; }

    /** Limit pointer activity to the locally selected rectangle of a combined framebuffer. */
    @Override public synchronized void setPointerViewport(int x, int y, int w, int h) {
        pointerViewX = Math.max(0, x);
        pointerViewY = Math.max(0, y);
        pointerViewW = w > 0 && h > 0 ? w : 0;
        pointerViewH = w > 0 && h > 0 ? h : 0;
        int adjustedX = clampPointerX(cursorX), adjustedY = clampPointerY(cursorY);
        if (adjustedX != cursorX || adjustedY != cursorY)
            sendPointer(adjustedX, adjustedY, buttonMask);
    }

    private int clampPointerX(int x) {
        int min = pointerViewW > 0 ? Math.min(width - 1, pointerViewX) : 0;
        int max = pointerViewW > 0 ? Math.min(width - 1,
                (long) pointerViewX + pointerViewW - 1 > Integer.MAX_VALUE
                        ? width - 1 : pointerViewX + pointerViewW - 1) : width - 1;
        return Math.max(min, Math.min(max, x));
    }

    private int clampPointerY(int y) {
        int min = pointerViewH > 0 ? Math.min(height - 1, pointerViewY) : 0;
        int max = pointerViewH > 0 ? Math.min(height - 1,
                (long) pointerViewY + pointerViewH - 1 > Integer.MAX_VALUE
                        ? height - 1 : pointerViewY + pointerViewH - 1) : height - 1;
        return Math.max(min, Math.min(max, y));
    }

    @Override public boolean supportsRemoteResize() { return extendedDesktopSize; }
    @Override public boolean supportsDisplaySwitch() { return appleDisplayList; }
    @Override public List<RemoteDisplay> getRemoteDisplays() { return remoteDisplays; }

    /** Apple Screen Sharing's SetDisplay message; null requests all displays combined. */
    @Override public boolean selectAppleDisplay(Long id) {
        if (!appleDisplayList || !appleServer) return false;
        if (id != null) {
            boolean found = false;
            for (RemoteDisplay display : remoteDisplays) if (display.id == id) found = true;
            if (!found) return false;
        }
        return enqueueOutbound(() -> {
            synchronized (writeLock) {
                AppleDisplayProtocol.writeSetDisplay(output, id);
            }
            listener.onDiagnostic(LogLevel.DEBUG, "Apple SetDisplay " + (id == null ? "all" : Long.toString(id)));
            requests.offer(RefreshReason.SUBSCRIPTION_REBIND, framebuffer.generation());
        });
    }

    /** This changes the Mac desktop only if its VNC server advertised RFB ExtendedDesktopSize. */
    @Override public boolean requestDesktopResize(int requestedWidth, int requestedHeight) {
        if (requestedWidth < 1 || requestedHeight < 1
                || (long) requestedWidth * requestedHeight > MAX_PIXELS
                || requestedWidth > 65535 || requestedHeight > 65535
                || !extendedDesktopSize || remoteDisplays.size() > 1) return false;
        return enqueueOutbound(() -> {
            synchronized (writeLock) {
                AppleDisplayProtocol.writeSetDesktopSize(output, requestedWidth, requestedHeight, primaryScreenId);
            }
            listener.onDiagnostic(LogLevel.DEBUG, "SetDesktopSize request " + requestedWidth + "x" + requestedHeight);
        });
    }

    /** Manually request a full screen update if the server sent a blank/incomplete frame. */
    @Override public boolean requestFullRefresh() {
        return requestRefresh(RefreshReason.USER_REFRESH);
    }

    @Override public boolean requestRefresh(RefreshReason reason) {
        return ready.get() && requests.offer(reason, framebuffer.generation());
    }

    @Override public void cancelPendingRefresh() {
        requests.cancelRecoveryIntent();
    }

    /**
     * Publishes a thread-safe full-frame snapshot from the validated local framebuffer without
     * sending a remote network request or blocking indefinitely behind slow reads (FR-05).
     */
    @Override public boolean requestLocalFrameSnapshot() {
        return requestLocalFrameSnapshot(0L);
    }

    @Override public boolean requestLocalFrameSnapshot(long expectedGeneration) {
        if (!ready.get() || closing || closed.get()) return false;
        if (expectedGeneration > 0L && framebuffer.generation() != expectedGeneration) return false;
        boolean acquired;
        try {
            acquired = framebuffer.tryLock(200);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            return false;
        }
        if (acquired) {
            try {
                if (!ready.get() || closing || closed.get()) return false;
                if (expectedGeneration > 0L && framebuffer.generation() != expectedGeneration) return false;
                FramebufferState.FullSnapshot snap = framebuffer.snapshotFullLocked();
                if (snap == null) return false;
                pendingLocalSnapshot.set(false);
                long now = pipeline.nowNs();
                pipeline.recordValidatedFramePublished(snap.generation(), snap.sequence(), true, now);
                listener.onDiagnostic(LogLevel.DEBUG, "FRAME_SYNC",
                        "Local frame snapshot published gen=" + snap.generation()
                                + " seq=" + snap.sequence() + " size=" + snap.width() + "x" + snap.height());
                FrameMetadata meta = FrameMetadata.trusted(
                        0L, snap.generation(), snap.sequence(), 0L, now,
                        true, false, false, encodingSwitch.snapshot().switchGeneration());
                listener.onValidatedFrame(meta, snap.width(), snap.height(), null, snap.pixels(), true);
                return true;
            } finally {
                framebuffer.unlock();
            }
        }
        // Reader is actively decoding a message; coalesce into the next message boundary without blocking I/O.
        if (!ready.get() || closing || closed.get()) return false;
        if (expectedGeneration > 0L && framebuffer.generation() != expectedGeneration) return false;
        pendingLocalSnapshot.set(true);
        return true;
    }

    private void resize(int w, int h) throws IOException {
        framebuffer.lock();
        try {
            long nextGeneration;
            try {
                nextGeneration = framebuffer.resize(w, h);
            } catch (DecodeException error) {
                throw protocolError(error.getMessage(), error);
            }
            pendingLocalSnapshot.set(false);
            long now = System.nanoTime();
            synchronized (this) {
                width = w;
                height = h;
                frameSize = new FrameSize(w, h);
                cursorX = clampPointerX(w / 2);
                cursorY = clampPointerY(h / 2);
            }
            waitingForSeedSince = now;
            if (applePush.onFramebufferResized(w, h)) {
                listener.onApplePushStatusChanged(applePush.status(w, h));
            }
            pipeline.recordGenerationChanged(nextGeneration, now);
            encodings.onResize(w, h);
            encodings.onLayoutChanged(++layoutGeneration);
            listener.onFrameGeneration(nextGeneration);
            listener.onFramebufferGeometryChanged(w, h,
                    appleDisplayInfo2Seen && appleActiveDisplayId >= 0 ? appleActiveDisplayId : null);
            listener.onPointerMoved(cursorX, cursorY, w, h);
        } finally {
            framebuffer.unlock();
        }
    }

    private boolean publishDisplays(List<RemoteDisplay> displays, boolean apple) {
        if (displays.isEmpty()) return false;
        if (!apple && appleDisplayList) return false; // Apple metadata has more useful IDs.
        if (AppleDisplayProtocol.equalDisplays(remoteDisplays, displays) && appleDisplayList == apple) return false;
        remoteDisplays = Collections.unmodifiableList(new ArrayList<>(displays));
        appleDisplayList = apple;
        encodings.onLayoutChanged(++layoutGeneration);
        listener.onDiagnostic(LogLevel.INFO, "Remote display layout: " + displays.size()
                + " screen(s), Apple switching=" + apple);
        listener.onRemoteDisplaysChanged(remoteDisplays, apple);
        return true;
    }

    private boolean readAppleDisplayInfo(DataInputStream in) throws IOException {
        AppleDisplayProtocol.DisplayInfoPayload payload = AppleDisplayProtocol.parseDisplayInfo(in);
        boolean resized = payload.fbWidth() > 0 && payload.fbHeight() > 0
                && (payload.fbWidth() != width || payload.fbHeight() != height);
        if (resized) resize(payload.fbWidth(), payload.fbHeight());
        boolean layoutChanged = !appleDisplayInfo2Seen && publishDisplays(payload.displays(), true);
        return resized || layoutChanged;
    }

    private boolean readAppleDisplayInfo2(DataInputStream in, int rectWidth, int rectHeight) throws IOException {
        AppleDisplayProtocol.DisplayInfo2Payload payload =
                AppleDisplayProtocol.parseDisplayInfo2(in, rectWidth, rectHeight);
        boolean firstDisplayInfo2 = !appleDisplayInfo2Seen;
        boolean switched = !firstDisplayInfo2 && payload.activeDisplayId() != appleActiveDisplayId;
        boolean resized = payload.fbWidth() > 0 && payload.fbHeight() > 0
                && (payload.fbWidth() != width || payload.fbHeight() != height);
        if (resized || switched) {
            resize(resized ? payload.fbWidth() : width, resized ? payload.fbHeight() : height);
        }
        appleActiveDisplayId = payload.activeDisplayId();
        appleDisplayInfo2Seen = true;
        boolean layoutChanged = publishDisplays(payload.displays(), true);
        listener.onFramebufferGeometryChanged(width, height, payload.activeDisplayId());
        if (switched || resized) {
            listener.onDiagnostic(LogLevel.DEBUG, "Apple framebuffer changed activeDisplay="
                    + payload.activeDisplayId() + " size=" + width + "x" + height);
        }
        return firstDisplayInfo2 || switched || resized || layoutChanged;
    }

    static int decodeRgb565(int value) {
        return PixelReader.decodeRgb565(value);
    }

    private record UpdateOutcome(boolean needsResizeRefresh, boolean hadPixels) { }

    /** Returns layout-change refresh flag and whether genuine pixel rectangles updated the framebuffer. */
    private UpdateOutcome readFramebufferUpdate(DataInputStream in, long firstByteNs, long decodeStart)
            throws IOException {
        in.readUnsignedByte(); // pad
        int count = in.readUnsignedShort();
        framebuffer.lock();
        try {
            int rawRects = 0, zlibRects = 0, zrleRects = 0, ardThousandsRects = 0, ardMvsRects = 0,
                    copyRects = 0, resizeRects = 0;
            List<FrameRegion> patches = framebuffer.isComplete() && listener.usesFrameRegions()
                    ? new ArrayList<>() : null;
            int[] initialBuffer = framebuffer.pixels();
            int[] lastPixelBuffer = null;
            long dirtyPixels = 0;
            long framePixelDecodedAtNs = 0L;
            boolean pixelMessageStarted = false;
            for (int i = 0; i < count; i++) {
                int x = in.readUnsignedShort(), y = in.readUnsignedShort();
                int w = in.readUnsignedShort(), h = in.readUnsignedShort();
                int encoding = in.readInt();
                if (encoding == EncodingId.DESKTOP_SIZE) { // DesktopSize: x/y must be zero
                    if (x != 0 || y != 0) throw protocolError("Invalid DesktopSize");
                    if (w != width || h != height) {
                        resize(w, h);
                        resizeRects++;
                    }
                    continue;
                }
                if (encoding == EncodingId.EXTENDED_DESKTOP_SIZE) { // ExtendedDesktopSize; x=reason, y=status
                    AppleDisplayProtocol.ExtendedDesktopSizePayload eds =
                            AppleDisplayProtocol.parseExtendedDesktopSize(in, y);
                    primaryScreenId = eds.primaryScreenId();
                    publishDisplays(eds.displays(), false);
                    if (!extendedDesktopSize) {
                        extendedDesktopSize = true;
                        listener.onResizeCapabilityChanged(true);
                    }
                    listener.onDiagnostic(LogLevel.DEBUG, "ExtendedDesktopSize reply reason=" + x + " status=" + y
                            + " size=" + w + "x" + h + " screens=" + eds.screenCount());
                    if (y == 0 && (w != width || h != height)) {
                        resize(w, h);
                        resizeRects++;
                    }
                    continue;
                }
                if (appleServer && encoding == EncodingId.ARD_DISPLAY_INFO) {
                    if (readAppleDisplayInfo(in)) resizeRects++;
                    continue;
                }
                if (appleServer && encoding == EncodingId.ARD_DISPLAY_INFO_2) {
                    if (readAppleDisplayInfo2(in, w, h)) resizeRects++;
                    continue;
                }
                if (appleServer && encoding == EncodingId.ARD_CURSOR_POS) continue; // Cursor position is in the rectangle header.
                if (appleServer && encoding == EncodingId.ARD_CURSOR_ALPHA) {
                    in.readInt(); // Cursor ID. The client already draws its local cursor.
                    int length = in.readInt();
                    if (length < 0 || length > 4 * 1024 * 1024) throw protocolError("Invalid Apple cursor length");
                    skip(in, length);
                    continue;
                }
                if (!pixelMessageStarted) {
                    pixelMessageStarted = true;
                    pipeline.recordMessageStarted(pipeline.nowNs());
                }
                DecodeResult result = RectangleDecodeDispatcher.decodePixelRectangle(
                        in, x, y, w, h, encoding, appleServer, encodingMode, encodingCapabilities,
                        encodings, framebuffer, decodeContext, pipeline, metrics, listener);
                encodingSwitch.onDecodedRectangle(encoding, result.updatesPixels());
                if (encoding == EncodingId.RAW) rawRects++;
                else if (encoding == EncodingId.ZLIB) zlibRects++;
                else if (encoding == EncodingId.ZRLE) zrleRects++;
                else if (encoding == EncodingId.ARD_THOUSANDS) ardThousandsRects++;
                else if (encoding == EncodingId.ARD_MVS) ardMvsRects++;
                else if (encoding == EncodingId.COPY_RECT) copyRects++;

                EncodingCapabilities before = encodingCapabilities;
                if (before != null) {
                    EncodingCapabilities updated = before.withObserved(encoding);
                    if (updated != before) {
                        encodingCapabilities = updated;
                        if (encoding == EncodingId.ARD_MVS && !before.observedArdMvs()) {
                            listener.onDiagnostic(LogLevel.INFO, "MVS",
                                    "MVS first observed effect=" + result.effect());
                        }
                        listener.onEncodingCapabilities(updated);
                    }
                }

                if (result.effect() == DecodeEffect.STATE_UPDATE && encoding == EncodingId.ARD_MVS) {
                    pipeline.recordMvsStateUpdate(pipeline.nowNs());
                } else if (result.updatesPixels()) {
                    pixelsSincePushSwitch.set(true);
                    if (applePush.isOutsideRestrictedRegion(x, y, w, h)) {
                        rectOutsideRegionSincePushSwitch.set(true);
                    }
                    framePixelDecodedAtNs = pipeline.nowNs();
                    pipeline.recordValidPixelDecoded(framePixelDecodedAtNs, true, encoding == EncodingId.ARD_MVS);
                    int[] currentPixels = framebuffer.pixels();
                    if (lastPixelBuffer != currentPixels) dirtyPixels = 0;
                    lastPixelBuffer = currentPixels;
                    dirtyPixels += result.pixelCount();
                    if (patches != null) {
                        List<DecodeResult.DirtyRect> dirtyRects = result.dirtyRects();
                        if (initialBuffer != currentPixels || dirtyRects.isEmpty()
                                || patches.size() + dirtyRects.size() > 128
                                || dirtyPixels > currentPixels.length) {
                            patches = null;
                        } else {
                            for (DecodeResult.DirtyRect dirty : dirtyRects) {
                                patches.add(framebuffer.snapshotRegion(
                                        dirty.x(), dirty.y(), dirty.width(), dirty.height()));
                            }
                        }
                    }
                }
            }
            int[] currentPixels = framebuffer.pixels();
            boolean hasPixels = lastPixelBuffer == currentPixels;
            long now = System.nanoTime();
            long elapsed = now - decodeStart;
            if (hasPixels) {
                lastPixel = now;
                metrics.received(elapsed, firstByteNs, (int) Math.min(100, dirtyPixels * 100 / currentPixels.length));
            }
            listener.onFrameTiming(firstByteNs < 0 ? -1 : TimeUnit.NANOSECONDS.toMillis(firstByteNs),
                    TimeUnit.NANOSECONDS.toMillis(elapsed), count);
            framebufferUpdates++;
            if (framebufferUpdates <= 8 || framebufferUpdates % 60 == 0 || resizeRects > 0)
                listener.onDiagnostic(LogLevel.DEBUG, "FramebufferUpdate #" + framebufferUpdates + " rects=" + count
                        + " raw=" + rawRects + " zlib=" + zlibRects + " zrle=" + zrleRects
                        + " ard1002=" + ardThousandsRects + " ard1011=" + ardMvsRects + " copy=" + copyRects
                        + " desktopSize=" + resizeRects + " size=" + width + "x" + height);
            boolean snapshotRequested = pendingLocalSnapshot.getAndSet(false);
            boolean completeTrusted = !framebuffer.isTainted() && framebuffer.isComplete();
            if ((hasPixels || snapshotRequested) && completeTrusted) {
                waitingForSeedSince = 0;
                if (hasPixels) setRefreshState(FrameRefreshState.CURRENT);
                if (initialBuffer != currentPixels || snapshotRequested) patches = null;
                long seq = framebuffer.nextSequence();
                long publishedAtNs = pipeline.nowNs();
                if (hasPixels) {
                    encodingSwitch.onTargetFramePublished(framebuffer.generation(), seq, now);
                }
                pipeline.recordValidatedFramePublished(framebuffer.generation(), seq, true, publishedAtNs);
                FrameMetadata meta = FrameMetadata.trusted(
                        0L, framebuffer.generation(), seq,
                        hasPixels ? framePixelDecodedAtNs : 0L,
                        publishedAtNs,
                        true,
                        false,
                        hasPixels,
                        encodingSwitch.snapshot().switchGeneration());
                listener.onValidatedFrame(meta, width, height, patches, currentPixels, false);
            }
            return new UpdateOutcome(resizeRects > 0, hasPixels);
        } finally {
            framebuffer.unlock();
        }
    }

    private static BusinessException protocolError(String message) {
        return AppleDisplayProtocol.protocolError(message, null);
    }

    private static BusinessException protocolError(String message, Throwable cause) {
        return AppleDisplayProtocol.protocolError(message, cause);
    }

    private static void skip(DataInputStream in, int count) throws IOException {
        AppleDisplayProtocol.skip(in, count);
    }

    /** Legacy VNC DES challenge-response, RFB SecurityType 2; password uses first 8 bytes. */
    public static byte[] encryptChallenge(byte[] challenge, String password) throws Exception {
        return RfbHandshake.encryptChallenge(challenge, password);
    }

    @FunctionalInterface private interface OutboundTask {
        void run() throws IOException;
    }

    private boolean enqueueOutbound(OutboundTask task) {
        if (!ready.get() || closing) return false;
        InputResult result = outbound.offer(new Work(Kind.CONTROL, 0, 0, 0, 0, 1,
                false, ignored -> task.run()), true);
        if (result == InputResult.REJECTED && backlogScheduled.compareAndSet(false, true))
            timers.execute(this::signalBacklog);
        return result.accepted();
    }

    private void sendWork(Work work) {
        if (!ready.get()) return;
        long start = System.nanoTime();
        if (work.input()) metrics.inputStarted(start - work.queuedAt);
        long readBefore = Math.max(lastProtocol, progress.lastRead);
        writingInput = work.input() || work.kind == Kind.CLEANUP;
        try {
            work.write.run(work.count);
            long sentAt = System.nanoTime();
            if (work.input()) metrics.inputSent(sentAt - start);
            if (work.meaningful) {
                pipeline.recordMeaningfulInputSent(work.inputKind, pipeline.nowNs());
                if (readBefore == Math.max(lastProtocol, progress.lastRead)
                        && lastInteraction <= readBefore) lastInteraction = sentAt;
            }
        } catch (IOException error) {
            finish(new BusinessException(Code.CONNECTION_FAILED, error));
        } catch (RuntimeException error) {
            finish(new BusinessException(Code.INTERNAL_ERROR, error));
        } finally {
            writingInput = false;
        }
    }

    private InputResult submit(Work work, boolean release) {
        if (!ready.get() || closing) return InputResult.CLOSED;
        InputResult result = outbound.offer(work, release);
        if (result.accepted() && work.meaningful) {
            pipeline.recordMeaningfulInputAccepted(work.inputKind, pipeline.nowNs());
        }
        if (result == InputResult.REJECTED && work.kind != Kind.MOVE) signalBacklog();
        return result;
    }

    private synchronized void signalBacklog() {
        if (closing || !ready.get()) return;
        requestedFailure = new BusinessException(Code.INPUT_BACKLOG);
        listener.onDiagnostic(LogLevel.WARN, "INPUT_QUEUE", "Capacity reached while accepting ordered input");
        listener.onInputBacklog();
        closeAfterInput();
    }

    private void pointerPacket(int x, int y, int buttons) throws IOException {
        output.writeByte(5);
        output.writeByte(buttons);
        output.writeShort(x);
        output.writeShort(y);
    }

    private void writePointer(int x, int y, int buttons) throws IOException {
        pointerPacket(x, y, buttons);
        output.flush();
        wireButtons = buttons;
        wireHeld = wireButtons != 0 || !wireKeys.isEmpty();
    }

    private Work pointer(Kind kind, int x, int y, int buttons, boolean meaningful, InputKind inputKind) {
        return new Work(kind, x, y, buttons, 0, 1, meaningful, inputKind,
                ignored -> writePointer(x, y, buttons));
    }

    synchronized InputResult sendPointer(int x, int y, int buttons) {
        if (!ready.get() || closing) return InputResult.CLOSED;
        updateCursor(x, y);
        int previous = buttonMask;
        boolean buttonChanged = buttons != previous;
        InputResult result = submit(pointer(Kind.INPUT, cursorX, cursorY, buttons,
                        buttonChanged, buttonChanged ? InputKind.BUTTON : InputKind.NONE),
                (previous & ~buttons) != 0);
        if (result.accepted()) buttonMask = buttons;
        return result;
    }

    @Override public synchronized InputResult setButtons(int buttons) {
        return buttons == buttonMask ? InputResult.IGNORED : sendPointer(cursorX, cursorY, buttons);
    }

    private void updateCursor(int x, int y) {
        cursorX = clampPointerX(x);
        cursorY = clampPointerY(y);
        listener.onPointerMoved(cursorX, cursorY, width, height);
    }

    @Override public synchronized InputResult sendRelativeMove(float dx, float dy) {
        if (!ready.get() || closing) return InputResult.CLOSED;
        float accumulatedX = dx + motionRemainderX, accumulatedY = dy + motionRemainderY;
        int wholeX = Math.round(accumulatedX), wholeY = Math.round(accumulatedY);
        motionRemainderX = accumulatedX - wholeX;
        motionRemainderY = accumulatedY - wholeY;
        return wholeX == 0 && wholeY == 0 ? InputResult.IGNORED
                : sendAbsoluteMove(cursorX + wholeX, cursorY + wholeY);
    }

    @Override public synchronized InputResult sendAbsoluteMove(int x, int y) {
        if (!ready.get() || closing) return InputResult.CLOSED;
        updateCursor(x, y);
        boolean dragging = buttonMask != 0;
        return submit(pointer(Kind.MOVE, cursorX, cursorY, buttonMask,
                dragging, dragging ? InputKind.DRAG : InputKind.NONE), false);
    }

    @Override public synchronized InputResult click(int button) {
        int atX = cursorX, atY = cursorY, previous = buttonMask;
        return submit(new Work(Kind.INPUT, atX, atY, previous, 0, 1, true, InputKind.CLICK, ignored -> {
            pointerPacket(atX, atY, previous | button);
            pointerPacket(atX, atY, previous);
            output.flush();
        }), false);
    }

    public void scroll(boolean up) { scrollSteps(up, 1); }

    @Override public synchronized InputResult scrollSteps(boolean up, int count) {
        int steps = Math.max(1, Math.min(8, count));
        int atX = cursorX, atY = cursorY, previous = buttonMask, wheel = up ? 8 : 16;
        return submit(new Work(Kind.WHEEL, atX, atY, previous, wheel, steps, true, InputKind.WHEEL, merged -> {
            for (int i = 0; i < merged; i++) {
                pointerPacket(atX, atY, previous | wheel);
                pointerPacket(atX, atY, previous);
            }
            output.flush();
        }), false);
    }

    @Override public synchronized InputResult sendKey(int keysym, boolean pressed) {
        if (keysym == 0 || (!pressed && !keysDown.contains(keysym))) return InputResult.IGNORED;
        InputResult result = submit(new Work(Kind.INPUT, 0, 0, 0, 0, 1, true, InputKind.KEY,
                ignored -> writeKey(keysym, pressed)), !pressed);
        if (result.accepted()) {
            if (pressed) keysDown.add(keysym);
            else keysDown.remove(keysym);
        }
        return result;
    }

    private void writeKey(int keysym, boolean pressed) throws IOException {
        output.writeByte(4);
        output.writeByte(pressed ? 1 : 0);
        output.writeShort(0);
        output.writeInt(keysym);
        output.flush();
        if (pressed) wireKeys.add(keysym);
        else wireKeys.remove(keysym);
        wireHeld = wireButtons != 0 || !wireKeys.isEmpty();
    }

    @Override public synchronized void releaseInput() {
        if (closing || !ready.get()) return;
        motionRemainderX = motionRemainderY = 0;
        if (keysDown.isEmpty() && buttonMask == 0) return;
        if (queueRelease(false)) clearInput();
        else signalBacklog();
    }

    private boolean queueRelease(boolean end) {
        List<Integer> keys = new ArrayList<>(keysDown);
        int x = cursorX, y = cursorY, buttons = buttonMask;
        return outbound.offer(new Work(end ? Kind.CLEANUP : Kind.CONTROL, x, y, buttons, 0, 1,
                false, ignored -> {
                    if (buttons != 0) writePointer(x, y, 0);
                    for (int key : keys) writeKey(key, false);
                    if (end) {
                        writingInput = false;
                        finish(requestedFailure);
                    }
                }), true).accepted();
    }

    private void clearInput() {
        keysDown.clear();
        buttonMask = 0;
        motionRemainderX = motionRemainderY = 0;
    }

    @Override public synchronized void closeAfterInput() {
        if (closing || closed.get()) return;
        closing = true;
        if (ready.get() && queueRelease(true)) {
            clearInput();
            synchronized (terminationLock) {
                if (!closed.get()) closeDeadline = timers.schedule(this::close, 500, TimeUnit.MILLISECONDS);
            }
        } else close();
    }

    @Override public void close() { finish(null); }

    // Never hold a writer or input lock while cancelling a blocked socket.
    private void finish(BusinessException error) {
        synchronized (terminationLock) {
            if (!closed.compareAndSet(false, true)) return;
            failure = requestedFailure == null ? error : requestedFailure;
            username = password = "";
            active.set(false);
            ready.set(false);
            if (closeDeadline != null) closeDeadline.cancel(false);
            if (authDeadline != null) authDeadline.cancel(false);
            if (watchdog != null) watchdog.cancel(false);
        }
        dialer.close();
        encodingSwitch.cancelDetailed("transport_closed",
                io.github.externalvnc.common.EncodingSwitchEvent.Reason.CANCELLED_DISCONNECT);
        requests.stop();
        outbound.stop();
        writer.shutdownNow();
        if (wireHeld || writingInput)
            listener.onDiagnostic(LogLevel.WARN, "INPUT_QUEUE", "Remote input release could not be confirmed");
    }
}
