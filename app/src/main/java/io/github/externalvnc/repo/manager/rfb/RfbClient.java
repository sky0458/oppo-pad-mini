package io.github.externalvnc.repo.manager.rfb;

import io.github.externalvnc.common.AuthMode;
import io.github.externalvnc.common.BusinessException;
import io.github.externalvnc.common.BusinessException.Code;
import io.github.externalvnc.common.ConnectionHealth;
import io.github.externalvnc.common.DesktopEvents;
import io.github.externalvnc.common.EncodingCapabilities;
import io.github.externalvnc.common.EncodingMode;
import io.github.externalvnc.common.EncodingSwitchEvent;
import io.github.externalvnc.common.EndpointFamily;
import io.github.externalvnc.common.FrameMetadata;
import io.github.externalvnc.common.FrameCapture;
import io.github.externalvnc.common.FramePipelineProgress;
import io.github.externalvnc.common.FramePipelineProgress.InputKind;
import io.github.externalvnc.common.FrameRate;
import io.github.externalvnc.common.FrameRefreshState;
import io.github.externalvnc.common.FrameRegion;
import io.github.externalvnc.common.InputResult;
import io.github.externalvnc.common.LogLevel;
import io.github.externalvnc.common.OperationIdentity;
import io.github.externalvnc.common.RecoveryRefreshEvent.Phase;
import io.github.externalvnc.common.RefreshReason;
import io.github.externalvnc.common.RemoteDisplay;
import io.github.externalvnc.common.RemoteResolution;
import io.github.externalvnc.common.SessionMetrics;
import io.github.externalvnc.common.TrafficControlMode.ApplePushStatus;
import io.github.externalvnc.common.TrafficControlMode.VerificationPhase;
import io.github.externalvnc.common.TrafficExperiment;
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
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Predicate;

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
    private final Predicate<TrafficExperiment> experiments;
    private final SessionMetrics metrics;
    private final FramePipelineProgress pipeline;
    private final FramebufferDamage damage;
    private FrameMetadata committedFrame;
    private long lastCapturedSequence;
    private final SocketProgress progress;
    private final Object writeLock = new Object();
    private final AtomicBoolean active = new AtomicBoolean();
    private final AtomicBoolean ready = new AtomicBoolean();
    private final AtomicBoolean closed = new AtomicBoolean();
    private final AtomicBoolean backlogScheduled = new AtomicBoolean();
    private final AtomicBoolean retryCapture = new AtomicBoolean();
    private final AtomicReference<SnapshotRequest> pendingLocalSnapshot = new AtomicReference<>();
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
    private volatile AppleDisplayProtocol.ExtendedDesktopSizePayload standardLayout;
    private final ResolutionController resolutions = new ResolutionController();
    private volatile boolean appleServer;
    private volatile boolean appleDisplayInfo2Seen;
    private volatile boolean appleDisplayList;
    private long appleActiveDisplayId = -1;
    private volatile List<RemoteDisplay> remoteDisplays = java.util.Collections.emptyList();
    private volatile int buttonMask;
    private final FramebufferState framebuffer = new FramebufferState();
    private final EncodingRegistry encodings = new EncodingRegistry();
    private PixelFormat pixelFormat = PixelFormat.RGB565_LE;
    private DecodeContext decodeContext;
    private int framebufferUpdates;
    private long layoutGeneration;
    private final FramebufferRequestCoordinator requests;
    private final OperationIdentity.SessionIdentity sessionIdentity;
    private volatile FrameRefreshState refreshState = FrameRefreshState.CURRENT;
    private volatile ApplePushController applePush = new ApplePushController(false);
    private final AtomicBoolean pixelsSincePushSwitch = new AtomicBoolean();
    private final AtomicBoolean rectOutsideRegionSincePushSwitch = new AtomicBoolean();
    private final EncodingSwitchCoordinator encodingSwitch = new EncodingSwitchCoordinator();

    private record FrameSize(int width, int height) { }
    private record SnapshotRequest(long generation, OperationIdentity identity) { }

    public RfbClient(String host, int port, String username, String password,
                     AuthMode authMode, DesktopEvents listener) {
        this(host, port, username, password, authMode, listener, new TcpDialer(null));
    }

    RfbClient(String host, int port, String username, String password,
              AuthMode authMode, DesktopEvents listener, TcpDialer dialer) {
        this(host, port, username, password, authMode, listener, dialer, TrafficExperiment::available);
    }

    RfbClient(String host, int port, String username, String password,
              AuthMode authMode, DesktopEvents listener, TcpDialer dialer, Predicate<TrafficExperiment> experiments) {
        this.host = host;
        this.experiments = experiments;
        this.port = port;
        this.username = username == null || authMode == AuthMode.VNC_PASSWORD ? "" : username.trim();
        this.password = password == null ? "" : password;
        this.authMode = authMode;
        this.listener = listener;
        damage = listener.usesFrameCapture() ? new FramebufferDamage() : null;
        sessionIdentity = listener.sessionIdentity();
        requests = new FramebufferRequestCoordinator(timers,
                request -> enqueueOutbound(() -> sendNextRequest(request), false), System::nanoTime,
                listener::onRecoveryRefreshEvent);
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
                        afterFramebufferUpdate(outcome);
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
                }
                queueEncodingAtBoundary();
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
        publishEncodingCapabilities();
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

    public EncodingCapabilities getEncodingCapabilities() { return encodingSwitch.capabilities(); }

    private void setEncodings() throws IOException {
        EncodingCapabilities initial;
        synchronized (writeLock) {
            initial = EncodingNegotiator.negotiate(output, encodingMode, appleServer, pixelFormat, encodings);
        }
        encodingSwitch.initialize(initial);
        listener.onDiagnostic(LogLevel.DEBUG, "CODEC",
                "SetEncodings protocol=" + (appleServer ? "AppleARD" : "StandardRFB")
                        + " configured=" + initial.configuredMode() + " effective=" + initial.effectiveMode()
                        + " advertised=" + initial.advertised() + " baseFormat=" + initial.basePixelFormat());
        if (initial.advertisedPixelEncodings().contains(EncodingId.ARD_MVS)) {
            listener.onDiagnostic(LogLevel.INFO, "MVS",
                    "MVS negotiated configured=" + initial.configuredMode()
                            + " effective=" + initial.effectiveMode());
        }
    }

    private boolean requestUpdate(FrameSize size, boolean full, boolean allowRearm) throws IOException {
        synchronized (writeLock) {
            output.writeByte(3); output.writeByte(full ? 0 : 1);
            output.writeShort(0); output.writeShort(0);
            output.writeShort(size.width); output.writeShort(size.height);
            boolean rearmed = full && allowRearm && applePush.writeDefaultSubscription(output, size.width, size.height);
            output.flush();
            metrics.requested(full);
            return rearmed;
        }
    }

    private boolean enqueueApplePush(long token) {
        if (token == 0L) return false;
        pixelsSincePushSwitch.set(false);
        rectOutsideRegionSincePushSwitch.set(false);
        listener.onApplePushStatusChanged(applePush.status(width, height));
        boolean queued = enqueueOutbound(() -> sendApplePush(token), false);
        if (!queued) applyApplePushReceipt(applePush.enqueueFailed(token, System.nanoTime()), null);
        return queued;
    }

    private void sendApplePush(long token) {
        ApplePushController.Change change;
        try {
            synchronized (writeLock) {
                FrameSize size = frameSize;
                change = applePush.writeClaimed(token, output, size.width, size.height);
            }
        } catch (IOException error) {
            applyApplePushReceipt(applePush.writeFailed(token), error);
            return;
        }
        if (change.changed()) pipeline.recordAppleSubscribeSent(pipeline.nowNs());
        applyApplePushReceipt(change, null);
    }

    private void applyApplePushReceipt(ApplePushController.Change change, IOException error) {
        if (!change.changed() || closed.get()) return;
        ApplePushStatus status = applePush.status(width, height);
        if (status.phase() == VerificationPhase.SEND_OUTCOME_UNKNOWN) {
            finish(new BusinessException(Code.APPLE_PUSH_SEND_UNCERTAIN, error));
        } else {
            requests.updateApplePush(status, applePush.rollbackUnconfirmedAt());
        }
        listener.onApplePushStatusChanged(status);
        listener.onDiagnostic(status.phase().applePushUncertain() ? LogLevel.WARN : LogLevel.DEBUG,
                "APPLE_PUSH", "phase=" + status.phase() + " revision=" + status.revision());
        if (change.rollbackToken() != 0L) enqueueApplePush(change.rollbackToken());
    }

    @Override public boolean allowsTrafficExperiment(TrafficExperiment experiment) {
        return experiments.test(experiment);
    }

    private boolean allowsAppleExperiment(TrafficExperiment experiment, boolean authorized) {
        return ready.get() && !closing && appleServer && authorized && allowsTrafficExperiment(experiment)
                && !encodingSwitch.isInFlight();
    }

    @Override public boolean requestApplePushThrottle(int intervalMs, boolean authorized,
                                                      long baselineBps, double baselineFps) {
        return allowsAppleExperiment(TrafficExperiment.APPLE_INTERVAL, authorized)
                && enqueueApplePush(applePush.requestThrottledPush(intervalMs, baselineBps, baselineFps,
                        System.nanoTime()));
    }

    @Override public boolean requestAppleRequestPaced(boolean authorized, long baselineBps, double baselineFps) {
        return allowsAppleExperiment(TrafficExperiment.APPLE_REQUEST_PACING, authorized)
                && enqueueApplePush(applePush.requestRequestPaced(baselineBps, baselineFps, System.nanoTime()));
    }

    @Override public boolean requestAppleRegionSubscription(int x, int y, int w, int h, boolean authorized,
                                                            long baselineBps, double baselineFps) {
        if (!allowsAppleExperiment(TrafficExperiment.APPLE_REGION, authorized)) return false;
        FrameSize size = frameSize;
        return enqueueApplePush(applePush.requestRegionRestriction(x, y, w, h, size.width, size.height,
                baselineBps, baselineFps, System.nanoTime()));
    }

    @Override public boolean rollbackApplePush(String reason) {
        var change = applePush.cancel(reason, System.nanoTime());
        applyApplePushReceipt(change, null);
        return change.changed();
    }

    @Override public ApplePushStatus evaluateApplePushVerification(long observedBps, double observedFps) {
        return evaluateApplePushVerification(observedBps, observedFps, 0);
    }

    @Override public ApplePushStatus evaluateApplePushVerification(long observedBps, double observedFps,
                                                                   int receivedFrames) {
        var change = applePush.observe(observedBps, observedFps, receivedFrames, pixelsSincePushSwitch.get(),
                rectOutsideRegionSincePushSwitch.get(), System.nanoTime());
        applyApplePushReceipt(change, null);
        return applePushStatus();
    }

    @Override public ApplePushStatus applePushStatus() {
        return applePush.status(width, height);
    }

    @Override public boolean requestRuntimeEncodingSwitch(EncodingMode target, boolean authorized, long token) {
        return requestEncodingSwitch(target, authorized, false, token);
    }

    @Override public boolean requestAutomaticEncodingSwitch(EncodingMode target, long token) {
        return requestEncodingSwitch(target, true, true, token);
    }

    private boolean requestEncodingSwitch(EncodingMode target, boolean authorized, boolean automatic, long token) {
        if (!allowsTrafficExperiment(TrafficExperiment.RUNTIME_ENCODING)
                || (automatic && !allowsTrafficExperiment(TrafficExperiment.AUTOMATIC_ENCODING))
                || applePush.blocksConflictingControls()) return false;
        EncodingCapabilities caps = encodingSwitch.capabilities();
        if (!ready.get() || closing || caps == null || target == null) return false;
        int[] ids = io.github.externalvnc.repo.manager.rfb.quality.EncodingPolicy.buildEncodings(
                target, appleServer, encodings);
        List<Integer> next = new ArrayList<>(ids.length);
        for (int id : ids) next.add(id);
        long now = System.nanoTime();
        var plan = automatic ? encodingSwitch.requestAutomaticSwitch(target, next, token, now)
                : encodingSwitch.requestSwitch(caps.effectiveMode(), target, caps.advertised(),
                        next, appleServer, authorized, token, now);
        if (plan == null) return false;
        emitEncodingSwitchEvent();
        queueEncodingAtBoundary();
        return true;
    }

    private void queueEncodingAtBoundary() {
        EncodingSwitchCoordinator.Plan plan;
        boolean rollback;
        synchronized (messageBoundaryLock) {
            if (inMessage || closing || !ready.get()) return;
            long now = System.nanoTime();
            var repair = encodingSwitch.takeRollbackForBoundaryFlush(now);
            rollback = repair != null;
            plan = rollback ? repair : encodingSwitch.takeReadyForBoundaryFlush(now);
        }
        if (plan == null) return;
        emitEncodingSwitchEvent();
        if (!enqueueOutbound(() -> sendEncoding(plan, rollback), false)
                && encodingSwitch.onEnqueueFailed(plan.switchGeneration(), System.nanoTime()) != null) {
            emitEncodingSwitchEvent();
        }
    }

    private void sendEncoding(EncodingSwitchCoordinator.Plan plan, boolean rollback) {
        long generation = plan.switchGeneration(), now = System.nanoTime();
        synchronized (messageBoundaryLock) {
            if (inMessage) {
                encodingSwitch.deferQueued(generation, rollback, now);
                return;
            }
            boolean began = rollback ? encodingSwitch.beginRollbackSend(generation, now)
                    : encodingSwitch.beginSending(generation, now);
            if (!began) return;
        }
        emitEncodingSwitchEvent();
        try {
            List<Integer> advertised = rollback ? plan.priorAdvertised() : plan.targetAdvertised();
            int[] wireIds = advertised.stream().mapToInt(Integer::intValue).toArray();
            synchronized (writeLock) {
                EncodingNegotiator.writeSetEncodings(output, wireIds);
            }
        } catch (IOException | RuntimeException error) {
            if (encodingSwitch.onSendFailed(generation, System.nanoTime()) != null) {
                finish(new BusinessException(Code.ENCODING_SWITCH_UNCERTAIN, error));
                emitEncodingSwitchEvent();
            }
            return;
        }
        onEncodingFlush(generation, rollback);
    }

    private void onEncodingFlush(long generation, boolean rollback) {
        long now = System.nanoTime();
        boolean accepted = rollback ? encodingSwitch.markRollbackFlushed(generation, now)
                : encodingSwitch.markFlushed(generation, now);
        if (!accepted) return;
        emitEncodingSwitchEvent();
        if (encodingSwitch.snapshot().state() == EncodingSwitchCoordinator.State.ROLLBACK_REQUESTED) {
            queueEncodingAtBoundary();
        } else if (!rollback) {
            requests.offer(RefreshReason.SUBSCRIPTION_REBIND, framebuffer.generation());
        }
    }

    @Override public void notifyFrameAppliedForEncodingSwitch(long generation, long sequence) {
        notifyFrameAppliedForEncodingSwitch(encodingSwitch.snapshot().switchGeneration(), generation, sequence);
    }

    @Override public void notifyFrameAppliedForEncodingSwitch(long switchGeneration, long generation, long sequence) {
        if (ready.get() && !closing && encodingSwitch.onFrameApplied(switchGeneration, generation, sequence)) {
            emitEncodingSwitchEvent();
        }
    }

    @Override public void cancelRuntimeEncodingSwitch(String reason) {
        if (encodingSwitch.cancelDetailed(reason, EncodingSwitchEvent.Reason.CANCELLED_PREEMPT) != null) {
            emitEncodingSwitchEvent();
            queueEncodingAtBoundary();
        }
    }

    @Override public void cancelRuntimeEncodingSwitch(long token, String reason) {
        if (encodingSwitch.cancelOwned(token, EncodingSwitchEvent.Reason.CANCELLED_PREEMPT,
                System.nanoTime()) != null) {
            emitEncodingSwitchEvent();
            queueEncodingAtBoundary();
        }
    }

    void checkEncodingSwitchTimeout(long now) {
        var outcome = encodingSwitch.checkTimeout(now);
        if (outcome == EncodingSwitchCoordinator.TimeoutOutcome.NONE) return;
        if (outcome == EncodingSwitchCoordinator.TimeoutOutcome.SEND_UNKNOWN) {
            finish(new BusinessException(Code.ENCODING_SWITCH_UNCERTAIN));
        }
        emitEncodingSwitchEvent();
        if (outcome != EncodingSwitchCoordinator.TimeoutOutcome.SEND_UNKNOWN) queueEncodingAtBoundary();
    }

    private void publishEncodingCapabilities() {
        var publication = encodingSwitch.capabilityPublication();
        listener.onEncodingCapabilities(publication.revision(), publication.capabilities());
    }

    private void emitEncodingSwitchEvent() {
        EncodingSwitchEvent event = encodingSwitch.toEvent();
        publishEncodingCapabilities();
        listener.onEncodingSwitchEvent(event);
        listener.onEncodingSwitchState(event.switchToken(), event.switchGeneration(), event.phase().name(),
                event.effective(), event.serverIgnored(), event.reason().name());
        listener.onDiagnostic(event.isTerminal() && !event.effective() ? LogLevel.WARN : LogLevel.DEBUG,
                "ENCODING_SWITCH", "phase=" + event.phase() + " generation=" + event.switchGeneration()
                        + " token=" + event.switchToken() + " reason=" + event.reason());
    }

    private void sendNextRequest(FramebufferRequestCoordinator.Request queued) throws IOException {
        FramebufferRequestCoordinator.Request request = requests.begin(queued, framebuffer.generation());
        if (request == null) return;
        RefreshReason reason = request.reason();
        if (reason == RefreshReason.APPLE_REARM) {
            sendAppleRearm(request);
            return;
        }
        boolean full = reason != RefreshReason.INCREMENTAL;
        long priorProgress = Math.max(progress.lastRead, lastProtocol);
        if (full && reason != RefreshReason.INITIAL_SYNC) setRefreshState(FrameRefreshState.REFRESHING);
        publishRefreshEvents(request.intents(), Phase.SENDING, pipeline.nowNs(), false);
        FrameSize size = frameSize;
        boolean rearmed = requestUpdate(size, full, reason != RefreshReason.DISPLAY_SELECTION);
        long wireFlushedAt = System.nanoTime();
        long pipelineFlushedAt = pipeline.nowNs();
        if (full) recordFullRefresh(reason, size, rearmed, pipelineFlushedAt);
        if (request.healthProbe() || request.manual() || (full && waitingForSeedSince != 0)) {
            health.flushedProbe(wireFlushedAt, priorProgress);
        }
        var intents = requests.sent(request, wireFlushedAt, pipelineFlushedAt);
        publishRefreshEvents(intents, Phase.FLUSHED, pipelineFlushedAt, rearmed);
        if (full) listener.onRecoveryRefreshSent(request.generation(), reason, pipelineFlushedAt, rearmed);
    }

    private void sendAppleRearm(FramebufferRequestCoordinator.Request request) throws IOException {
        synchronized (writeLock) {
            FrameSize size = frameSize;
            if (!applePush.writeDefaultSubscription(output, size.width, size.height)) return;
            output.flush();
        }
        pipeline.recordAppleSubscribeSent(pipeline.nowNs());
        requests.sent(request, System.nanoTime());
        listener.onDiagnostic(LogLevel.DEBUG, "APPLE_PUSH", "action=REARM_SENT");
    }

    private void recordFullRefresh(RefreshReason reason, FrameSize size, boolean rearmed, long flushedAt) {
        pipeline.recordRefreshSent(flushedAt);
        if (rearmed) {
            pipeline.recordAppleSubscribeSent(flushedAt);
            listener.onDiagnostic(LogLevel.INFO, "APPLE_PUSH",
                    "action=RESUBSCRIBE_SENT reason=" + reason + " size=" + size.width + "x" + size.height);
        }
        listener.onDiagnostic(LogLevel.DEBUG, "FRAME_SYNC", "Full frame request sent reason=" + reason
                + " size=" + size.width + "x" + size.height + " applePush=" + appleServer);
    }

    private void publishRefreshEvents(List<FramebufferRequestCoordinator.Intent> intents, Phase phase,
                                      long time, boolean rearmed) {
        for (var intent : intents) {
            if (intent.owner() != null) listener.onRecoveryRefreshEvent(intent.event(phase, time, rearmed));
        }
    }

    private void checkHealth() {
        if (!ready.get() || closing) return;
        long now = System.nanoTime();
        checkResolutionTimeout(now);
        if (!ready.get()) return;
        pipeline.recordSocketState(progress.lastRead, progress.lastWrite,
                progress.readingSince, progress.writingSince);
        var snapshot = new TransportHealthWatchdog.Progress(progress.lastRead, lastProtocol,
                progress.readingSince, progress.writingSince, messageSince, lastInteraction, waitingForSeedSince);
        listener.onTransportProgress(new TransportProgress(age(now, snapshot.read()), age(now, snapshot.protocol()),
                age(now, lastPixel), age(now, snapshot.messageSince()), age(now, snapshot.readingSince()),
                age(now, snapshot.writingSince())));
        boolean activeLargeMessage = messageSince > 0L
                && (progress.readingSince == 0L || now - Math.max(progress.lastRead, progress.readingSince) < 15_000_000_000L);
        var expired = requests.expire(pipeline.nowNs(), activeLargeMessage);
        if (expired != null) {
            var request = expired.request();
            long stamp = expired.receiptNs();
            listener.onDiagnostic(LogLevel.WARN, "FRAME_RECOVERY", "Remote refresh timed out reason=" + request.reason());
            publishRefreshEvents(request.intents(), Phase.TIMED_OUT, stamp, false);
            listener.onRecoveryRefreshTimedOut(request.generation(), request.reason(), stamp);
        }
        checkApplePushDeadline(now);
        if (!ready.get()) return;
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

    void checkResolutionTimeout(long now) {
        RemoteResolution.Phase before = resolutions.status().phase();
        if (resolutions.expire(now)) finish(new BusinessException(Code.TRANSPORT_STALLED));
        if (before != resolutions.status().phase()) listener.onResolutionChanged();
    }

    void checkApplePushDeadline(long now) {
        applyApplePushReceipt(applePush.checkDeadline(now), null);
        switch (requests.checkAppleFallback(now)) {
            case REQUEST_FULL -> requests.offer(RefreshReason.SUBSCRIPTION_REBIND, framebuffer.generation());
            case EXPIRED -> finish(new BusinessException(Code.TRANSPORT_STALLED));
            default -> { }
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

    @Override public boolean supportsRemoteResize() {
        var layout = standardLayout;
        return layout != null && layout.screenCount() == 1 && layout.displays().size() == 1
                && !appleServer && allowsTrafficExperiment(TrafficExperiment.REMOTE_RESOLUTION);
    }
    @Override public boolean supportsDisplaySwitch() { return appleDisplayList; }
    @Override public List<RemoteDisplay> getRemoteDisplays() { return remoteDisplays; }

    /** Apple Screen Sharing's SetDisplay message; null requests all displays combined. */
    @Override public boolean selectAppleDisplay(Long id) {
        if (!appleDisplayList || !applePush.allowsPrivateControl() || resolutions.status().phase().pending())
            return false;
        if (id != null) {
            boolean found = false;
            for (RemoteDisplay display : remoteDisplays) if (display.id == id) found = true;
            if (!found) return false;
        }
        return enqueueOutbound(() -> {
            long previousGeneration = framebuffer.generation();
            synchronized (writeLock) {
                if (!applePush.allowsPrivateControl()) return;
                AppleDisplayProtocol.writeSetDisplay(output, id);
            }
            listener.onDiagnostic(LogLevel.DEBUG, "Apple SetDisplay " + (id == null ? "all" : Long.toString(id)));
            if (previousGeneration == framebuffer.generation())
                requests.offer(RefreshReason.DISPLAY_SELECTION, previousGeneration);
        });
    }

    @Override public boolean requestDesktopResize(int requestedWidth, int requestedHeight) {
        if (!supportsRemoteResize() || !ready.get() || closing || encodingSwitch.isInFlight()
                || requestedWidth < 1 || requestedHeight < 1
                || (long) requestedWidth * requestedHeight > MAX_PIXELS
                || requestedWidth > 65535 || requestedHeight > 65535) return false;
        var layout = standardLayout;
        FrameSize current = frameSize;
        var command = resolutions.queue(sessionIdentity, framebuffer.generation(),
                new RemoteResolution.Size(current.width, current.height),
                new RemoteResolution.Size(requestedWidth, requestedHeight),
                layout.primaryScreenId(), layout.primaryScreenFlags(), System.nanoTime());
        if (command == null) return false;
        boolean queued = enqueueOutbound(() -> sendResolution(command), false);
        if (!queued) resolutions.rejected(command);
        listener.onResolutionChanged();
        return queued;
    }

    private void sendResolution(ResolutionController.Command command) throws IOException {
        synchronized (writeLock) {
            if (!resolutions.claim(command, framebuffer.generation(), System.nanoTime())) {
                listener.onResolutionChanged();
                return;
            }
            AppleDisplayProtocol.writeSetDesktopSize(output, command.size().width(), command.size().height(),
                    command.screen(), command.flags());
        }
        if (resolutions.flushed(command, System.nanoTime())) finish(new BusinessException(Code.TRANSPORT_STALLED));
        listener.onResolutionChanged();
    }

    @Override public RemoteResolution resolution() {
        if (supportsRemoteResize()) return resolutions.status();
        return standardLayout == null ? RemoteResolution.unavailable()
                : new RemoteResolution(RemoteResolution.Phase.UNVERIFIED, null, null);
    }

    @Override public boolean restoreDesktopResolution() {
        var original = resolutions.restorable(framebuffer.generation());
        return original != null && requestDesktopResize(original.width(), original.height());
    }

    @Override public void resolutionFrameApplied(long generation, int w, int h) {
        if (resolutions.applied(generation, new RemoteResolution.Size(w, h))) listener.onResolutionChanged();
    }

    /** Manually request a full screen update if the server sent a blank/incomplete frame. */
    @Override public boolean requestFullRefresh() {
        return requestRefresh(RefreshReason.USER_REFRESH);
    }

    @Override public boolean requestRefresh(RefreshReason reason) {
        return ready.get() && requests.offer(reason, framebuffer.generation());
    }

    @Override public boolean requestRefresh(RefreshReason reason, OperationIdentity identity) {
        return ready.get() && !closing && ownsRecovery(identity)
                && identity.frame().frameGeneration() == framebuffer.generation()
                && requests.offer(reason, framebuffer.generation(), identity);
    }

    @Override public void cancelPendingRefresh(OperationIdentity identity) {
        if (ownsRecovery(identity)) requests.cancel(identity);
    }

    private boolean ownsRecovery(OperationIdentity identity) {
        return identity != null && identity.session().equals(sessionIdentity)
                && identity.operationType() == OperationIdentity.OperationType.FRAME_RECOVERY_L3;
    }

    /**
     * Publishes a thread-safe full-frame snapshot from the validated local framebuffer without
     * sending a remote network request or blocking indefinitely behind slow reads (FR-05).
     */
    @Override public boolean requestLocalFrameSnapshot() {
        return requestLocalFrameSnapshot(0L);
    }

    @Override public boolean requestLocalFrameSnapshot(long expectedGeneration) {
        return publishLocalSnapshot(new SnapshotRequest(expectedGeneration, null));
    }

    @Override public boolean requestLocalFrameSnapshot(OperationIdentity identity) {
        return identity.session().equals(sessionIdentity)
                && publishLocalSnapshot(new SnapshotRequest(identity.frame().frameGeneration(), identity));
    }

    private boolean publishLocalSnapshot(SnapshotRequest request) {
        if (!canPublishSnapshot(request)) return false;
        if (supportsFrameCapture()) {
            pendingLocalSnapshot.accumulateAndGet(request, RfbClient::latestSnapshot);
            listener.onFrameAvailable(framebuffer.generation(), true);
            return true;
        }
        boolean acquired;
        try {
            acquired = framebuffer.tryLock(200);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            return false;
        }
        if (!acquired) {
            if (!canPublishSnapshot(request)) return false;
            pendingLocalSnapshot.accumulateAndGet(request, RfbClient::latestSnapshot);
            return true;
        }
        try {
            if (!canPublishSnapshot(request)) return false;
            FramebufferState.FullSnapshot snap = framebuffer.snapshotFullLocked();
            if (snap == null) return false;
            long now = pipeline.nowNs();
            pipeline.recordValidatedFramePublished(snap.generation(), snap.sequence(), true, now);
            listener.onDiagnostic(LogLevel.DEBUG, "FRAME_SYNC",
                    "Local frame snapshot published gen=" + snap.generation()
                            + " seq=" + snap.sequence() + " size=" + snap.width() + "x" + snap.height());
            FrameMetadata meta = FrameMetadata.trusted(0L, snap.generation(), snap.sequence(), 0L, now,
                    true, false, false, 0L);
            listener.onValidatedFrame(meta.forSnapshot(request.identity()), snap.width(), snap.height(), null, snap.pixels(), true);
            return true;
        } finally {
            framebuffer.unlock();
        }
    }

    @Override public boolean supportsFrameCapture() { return damage != null; }

    @Override public FrameCapture captureFrame(long generation, boolean baseline) {
        if (damage == null || !ready.get() || closing) return null;
        long started = System.nanoTime();
        retryCapture.set(true);
        try {
            if (!framebuffer.tryLock(40)) return null;
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            return null;
        }
        long lockedAt = System.nanoTime();
        retryCapture.set(false);
        try {
            return captureTrustedFrame(generation, baseline);
        } finally {
            framebuffer.unlock();
            metrics.recordStage(SessionMetrics.Stage.LOCK_WAIT, lockedAt - started);
            metrics.recordStage(SessionMetrics.Stage.LOCK_HELD, System.nanoTime() - lockedAt);
        }
    }

    private FrameCapture captureTrustedFrame(long generation, boolean baseline) {
        if (generation != framebuffer.generation() || !framebuffer.isComplete() || committedFrame == null) return null;
        SnapshotRequest snapshot = pendingLocalSnapshot.get();
        boolean rebuilding = matchesSnapshot(snapshot);
        long now = pipeline.nowNs();
        long sequence = rebuilding || committedFrame.frameSequence() <= lastCapturedSequence
                ? framebuffer.nextSequence() : committedFrame.frameSequence();
        FrameMetadata meta = rebuilding
                ? FrameMetadata.trusted(0, generation, sequence, 0, now, true, false, false, 0)
                        .forSnapshot(snapshot.identity())
                : committedFrame.publishedAt(sequence, now);
        FrameCapture capture = damage.capture(framebuffer, meta, baseline || rebuilding, rebuilding, metrics,
                () -> notifyPendingFrame(generation));
        if (capture != null) {
            lastCapturedSequence = sequence;
            if (rebuilding) pendingLocalSnapshot.compareAndSet(snapshot, null);
            pipeline.recordValidatedFramePublished(generation, meta.frameSequence(), true, now);
            pipeline.recordPendingPixels(generation, damage.pendingPixels(), damage.pendingSince());
            metrics.framePublished();
        }
        return capture;
    }

    private boolean matchesSnapshot(SnapshotRequest snapshot) {
        return snapshot != null && (snapshot.generation() <= 0 || snapshot.generation() == framebuffer.generation());
    }

    private void notifyPendingFrame(long generation) {
        if (ready.get() && generation == framebuffer.generation()) {
            pipeline.recordPendingPixels(generation, damage.pendingPixels(), damage.pendingSince());
            listener.onFrameAvailable(generation, false);
        }
    }

    private boolean canPublishSnapshot(SnapshotRequest request) {
        return ready.get() && !closing && !closed.get()
                && (request.generation() <= 0L || framebuffer.generation() == request.generation());
    }

    private static SnapshotRequest latestSnapshot(SnapshotRequest previous, SnapshotRequest next) {
        if (previous == null || previous.identity() == null) return next;
        if (next.identity() == null || next.identity().operationToken() < previous.identity().operationToken()) return previous;
        return next;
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
            pendingLocalSnapshot.set(null);
            committedFrame = null;
            if (damage != null) damage.reset(nextGeneration, w, h);
            long now = System.nanoTime();
            synchronized (this) {
                width = w;
                height = h;
                frameSize = new FrameSize(w, h);
                cursorX = clampPointerX(w / 2);
                cursorY = clampPointerY(h / 2);
            }
            waitingForSeedSince = now;
            applyApplePushReceipt(applePush.onFramebufferResized(now), null);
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
        if (!appleDisplayInfo2Seen) publishDisplays(payload.displays(), true);
        return resized;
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
        publishDisplays(payload.displays(), true);
        listener.onFramebufferGeometryChanged(width, height, payload.activeDisplayId());
        if (switched || resized) {
            listener.onDiagnostic(LogLevel.DEBUG, "Apple framebuffer changed activeDisplay="
                    + payload.activeDisplayId() + " size=" + width + "x" + height);
        }
        return switched || resized;
    }

    private boolean readExtendedDesktopSize(DataInputStream in, int reason, int status, int w, int h)
            throws IOException {
        var layout = AppleDisplayProtocol.parseExtendedDesktopSize(in, status);
        var size = new RemoteResolution.Size(w, h);
        if (reason == 1 && status != 0) {
            resolutions.response(reason, status, size, layout.primaryScreenId(), framebuffer.generation(), System.nanoTime());
            listener.onResolutionChanged();
            return false;
        }
        AppleDisplayProtocol.validateLayout(layout, w, h);
        boolean discovered = standardLayout == null;
        standardLayout = layout;
        publishDisplays(layout.displays(), false);
        boolean resized = w != width || h != height;
        if (resized) resize(w, h);
        resolutions.response(reason, 0, size, layout.primaryScreenId(), framebuffer.generation(), System.nanoTime());
        if (discovered) listener.onResizeCapabilityChanged(supportsRemoteResize());
        listener.onResolutionChanged();
        return resized;
    }

    static int decodeRgb565(int value) {
        return PixelReader.decodeRgb565(value);
    }

    private record UpdateOutcome(boolean needsResizeRefresh, boolean hadPixels, long generation, boolean first) { }

    private void afterFramebufferUpdate(UpdateOutcome outcome) {
        if (outcome.needsResizeRefresh()) requests.offer(RefreshReason.DESKTOP_RESIZE, framebuffer.generation());
        else if (appleServer && outcome.first() && outcome.generation() > 1)
            requests.offer(RefreshReason.APPLE_REARM, outcome.generation());
        if (outcome.generation() > 0 || retryCapture.getAndSet(false))
            listener.onFrameAvailable(framebuffer.generation(), outcome.first());
    }

    /** Returns layout-change refresh flag and whether genuine pixel rectangles updated the framebuffer. */
    private UpdateOutcome readFramebufferUpdate(DataInputStream in, long firstByteNs, long decodeStart)
            throws IOException {
        in.readUnsignedByte(); // pad
        int count = in.readUnsignedShort();
        long beforeLock = System.nanoTime();
        framebuffer.lock();
        long lockedAt = System.nanoTime();
        try {
            int rawRects = 0, zlibRects = 0, zrleRects = 0, ardThousandsRects = 0, ardMvsRects = 0,
                    copyRects = 0, resizeRects = 0;
            List<FrameRegion> patches = damage == null && framebuffer.isComplete() && listener.usesFrameRegions()
                    ? new ArrayList<>() : null;
            int[] initialBuffer = framebuffer.pixels();
            int[] lastPixelBuffer = null;
            int[] targetPixelBuffer = null;
            long targetSwitchGeneration = 0;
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
                        resolutions.independentGeometry(framebuffer.generation());
                        resizeRects++;
                    }
                    continue;
                }
                if (encoding == EncodingId.EXTENDED_DESKTOP_SIZE) { // ExtendedDesktopSize; x=reason, y=status
                    if (readExtendedDesktopSize(in, x, y, w, h)) resizeRects++;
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
                EncodingCapabilities before = encodingSwitch.capabilities();
                DecodeResult result = RectangleDecodeDispatcher.decodePixelRectangle(
                        in, x, y, w, h, encoding, appleServer, before.effectiveMode(), before,
                        encodings, framebuffer, decodeContext, pipeline, metrics, listener);
                long verified = encodingSwitch.observeRectangle(encoding, result.updatesPixels());
                if (verified != 0) {
                    targetSwitchGeneration = verified;
                    targetPixelBuffer = framebuffer.pixels();
                }
                if (encoding == EncodingId.RAW) rawRects++;
                else if (encoding == EncodingId.ZLIB) zlibRects++;
                else if (encoding == EncodingId.ZRLE) zrleRects++;
                else if (encoding == EncodingId.ARD_THOUSANDS) ardThousandsRects++;
                else if (encoding == EncodingId.ARD_MVS) ardMvsRects++;
                else if (encoding == EncodingId.COPY_RECT) copyRects++;

                EncodingCapabilities current = encodingSwitch.capabilities();
                if (current != before) {
                    if (encoding == EncodingId.ARD_MVS && !before.observedArdMvs()) {
                        listener.onDiagnostic(LogLevel.INFO, "MVS", "MVS first observed effect=" + result.effect());
                    }
                    publishEncodingCapabilities();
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
                    if (damage != null) damage.mark(result, framePixelDecodedAtNs);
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
            metrics.updateParsed();
            SnapshotRequest snapshot = damage == null ? pendingLocalSnapshot.getAndSet(null) : null;
            boolean snapshotRequested = matchesSnapshot(snapshot);
            boolean completeTrusted = framebuffer.isComplete();
            if ((hasPixels || snapshotRequested) && completeTrusted) {
                waitingForSeedSince = 0;
                if (hasPixels) onTrustedPixels(now);
                if (initialBuffer != currentPixels || snapshotRequested) patches = null;
                long seq = framebuffer.nextSequence();
                long publishedAtNs = pipeline.nowNs();
                long encodingEvidence = hasPixels && targetPixelBuffer == currentPixels ? targetSwitchGeneration : 0L;
                if (encodingEvidence > 0L) {
                    encodingSwitch.onTargetFramePublished(encodingEvidence, framebuffer.generation(), seq, now);
                }
                FrameMetadata meta = FrameMetadata.trusted(
                        0L, framebuffer.generation(), seq,
                        hasPixels ? framePixelDecodedAtNs : 0L,
                        publishedAtNs,
                        true,
                        false,
                        hasPixels,
                        encodingEvidence);
                if (!hasPixels && snapshotRequested) meta = meta.forSnapshot(snapshot.identity());
                return commitFramebufferUpdate(meta, resizeRects > 0, hasPixels, patches, currentPixels);
            }
            return new UpdateOutcome(resizeRects > 0, hasPixels, 0, false);
        } finally {
            framebuffer.unlock();
            metrics.recordStage(SessionMetrics.Stage.LOCK_WAIT, lockedAt - beforeLock);
            metrics.recordStage(SessionMetrics.Stage.LOCK_HELD, System.nanoTime() - lockedAt);
        }
    }

    private UpdateOutcome commitFramebufferUpdate(FrameMetadata meta, boolean resized, boolean hasPixels,
                                                  List<FrameRegion> patches, int[] pixels) {
        metrics.frameCommitted();
        if (damage != null) {
            boolean first = committedFrame == null;
            committedFrame = meta;
            pipeline.recordTrustedFrameDecoded(meta.frameGeneration(), meta.frameSequence(), true, meta.publishedAtNs());
            pipeline.recordPendingPixels(meta.frameGeneration(), damage.pendingPixels(), damage.pendingSince());
            return new UpdateOutcome(resized && !hasPixels, hasPixels, meta.frameGeneration(), first);
        }
        pipeline.recordValidatedFramePublished(meta.frameGeneration(), meta.frameSequence(), true, meta.publishedAtNs());
        metrics.framePublished();
        listener.onValidatedFrame(meta, width, height, patches, pixels, false);
        return new UpdateOutcome(resized, hasPixels, 0, false);
    }

    private void onTrustedPixels(long now) {
        if (appleServer) requests.onTrustedAppleFallbackFrame(now);
        setRefreshState(FrameRefreshState.CURRENT);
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

    private boolean enqueueOutbound(OutboundTask task) { return enqueueOutbound(task, true); }

    private boolean enqueueOutbound(OutboundTask task, boolean fatalOnRejection) {
        if (!ready.get() || closing) return false;
        InputResult result = outbound.offer(new Work(Kind.CONTROL, 0, 0, 0, 0, 1,
                false, ignored -> task.run()), true);
        if (fatalOnRejection && result == InputResult.REJECTED && backlogScheduled.compareAndSet(false, true))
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
        if (damage != null) damage.close();
        encodingSwitch.transportClosed(System.nanoTime());
        requests.stop();
        outbound.stop();
        writer.shutdownNow();
        if (wireHeld || writingInput)
            listener.onDiagnostic(LogLevel.WARN, "INPUT_QUEUE", "Remote input release could not be confirmed");
    }
}
