package io.github.externalvnc.repo.manager.rfb;

import io.github.externalvnc.common.AuthMode;
import io.github.externalvnc.common.BoundedMessageProgress;
import io.github.externalvnc.common.BusinessException;
import io.github.externalvnc.common.BusinessException.Code;
import io.github.externalvnc.common.ConnectionHealth;
import io.github.externalvnc.common.DesktopEvents;
import io.github.externalvnc.common.DisplaySwitchCommand;
import io.github.externalvnc.common.EncodingCapabilities;
import io.github.externalvnc.common.EncodingMode;
import io.github.externalvnc.common.EncodingSwitchEvent;
import io.github.externalvnc.common.EndpointFamily;
import io.github.externalvnc.common.FrameMetadata;
import io.github.externalvnc.common.FrameCapture;
import io.github.externalvnc.common.FrameDelivery;
import io.github.externalvnc.common.FramePipelineProgress;
import io.github.externalvnc.common.FramePipelineProgress.InputKind;
import io.github.externalvnc.common.FrameRate;
import io.github.externalvnc.common.FrameRefreshState;
import io.github.externalvnc.common.InputResult;
import io.github.externalvnc.common.LogLevel;
import io.github.externalvnc.common.OperationIdentity;
import io.github.externalvnc.common.RecoveryRefreshEvent.Phase;
import io.github.externalvnc.common.RefreshReason;
import io.github.externalvnc.common.RemoteDisplay;
import io.github.externalvnc.common.RemoteResolution;
import io.github.externalvnc.common.ResolutionEvidence;
import io.github.externalvnc.common.SessionMetrics;
import io.github.externalvnc.common.TrafficControlMode.ApplePushStatus;
import io.github.externalvnc.common.TrafficControlMode.VerificationPhase;
import io.github.externalvnc.common.TrafficExperiment;
import io.github.externalvnc.common.TransportCloseReason;
import io.github.externalvnc.common.TransportProgress;
import io.github.externalvnc.repo.RemoteConnection;
import io.github.externalvnc.repo.manager.rfb.OutboundScheduler.Kind;
import io.github.externalvnc.repo.manager.rfb.OutboundScheduler.Work;
import io.github.externalvnc.repo.manager.rfb.codec.DecodeContext;
import io.github.externalvnc.repo.manager.rfb.codec.DecodeEffect;
import io.github.externalvnc.repo.manager.rfb.codec.DecodeResult;
import io.github.externalvnc.repo.manager.rfb.codec.EncodingId;
import io.github.externalvnc.repo.manager.rfb.codec.EncodingRegistry;
import io.github.externalvnc.repo.manager.rfb.codec.PixelFormat;
import io.github.externalvnc.repo.manager.rfb.codec.WireInput;
import io.github.externalvnc.repo.manager.rfb.quality.EncodingNegotiator;
import io.github.externalvnc.repo.manager.rfb.quality.EncodingSwitchCoordinator;
import java.io.BufferedOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.net.Inet6Address;
import java.net.Socket;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Predicate;

/**
 * Minimal pure-Java open-source RFB/VNC client (RFC 6143).
 * Security: VncAuth/None/Apple DH (type 30). Encodings: delegated via EncodingRegistry.
 * No TLS or session-wide encryption; use a trusted encrypted tunnel.
 */
public final class RfbClient implements RemoteConnection {
    private final String host;
    private volatile String username, password;
    private final AuthMode authMode;
    private final int port;
    private final DesktopEvents listener;
    private final TcpDialer dialer;
    private final Predicate<TrafficExperiment> experiments;
    private final SessionMetrics metrics;
    private final RfbInputWire inputWire;
    private final FramePipelineProgress pipeline;
    private volatile PixelDataPlane pixelPlane;
    private final PixelBackendSelector backendSelector;
    private final SocketProgress progress;
    private final Object writeLock = new Object();
    private final AtomicBoolean active = new AtomicBoolean();
    private final AtomicBoolean ready = new AtomicBoolean();
    private final AtomicBoolean closed = new AtomicBoolean();
    private final AtomicBoolean backlogScheduled = new AtomicBoolean();
    private static final ScheduledThreadPoolExecutor timers = new ScheduledThreadPoolExecutor(1, task -> {
        Thread thread = new Thread(task, "rfb-timers");
        thread.setDaemon(true);
        return thread;
    });
    static {
        timers.setRemoveOnCancelPolicy(true);
    }
    private final RfbKeyState keysDown = new RfbKeyState(); // Accepted, including queued keys.
    private final ExecutorService writer = Executors.newSingleThreadExecutor(task -> {
        Thread thread = new Thread(task, "rfb-outbound");
        thread.setDaemon(true);
        return thread;
    });
    private final OutboundScheduler outbound;
    private final Object terminationLock = new Object();
    private final Object messageBoundaryLock = new Object();
    private boolean inMessage;
    private volatile boolean closing, writingInput;
    private volatile long lastInteraction, lastProtocol, messageSince, waitingForSeedSince, lastPixel;
    private record TrustedSeed(long generation, long atNs) { }
    private volatile TrustedSeed lastTrustedSeed;
    private final AppleWakeRearm wakeRearm = new AppleWakeRearm(); // outbound writer only
    private final TransportHealthWatchdog health = new TransportHealthWatchdog();
    private volatile ConnectionHealth healthState = ConnectionHealth.HEALTHY;
    private volatile ScheduledFuture<?> authDeadline, watchdog;
    private volatile ScheduledFuture<?> closeDeadline;
    private volatile BusinessException requestedFailure;
    private volatile BusinessException failure;
    private volatile TransportCloseReason closeRequested = TransportCloseReason.UNKNOWN;
    private volatile DataOutputStream output;
    private volatile WireInput receive;
    private volatile Socket receiveSocket;
    private TcpDialer.DirectReceive nativeReceive; // reader-owned
    private volatile BoundedReceiveInput prefetch;
    private long lastReceiveReport;
    private volatile int width, height, cursorX, cursorY;
    private volatile FrameSize frameSize;
    private volatile PointerBounds pointerBounds = PointerBounds.FULL;
    private float motionRemainderX, motionRemainderY;
    private long lastLocalPointerNs;
    private volatile int targetFps = 30;
    private volatile boolean fastColor = true;
    private volatile EncodingMode encodingMode = EncodingMode.AUTO;
    private final RfbResolution resolutions;
    private final RfbResizeRequests resizeRequests;
    private final RfbDisplayRequests displayRequests;
    private volatile boolean appleServer;
    private volatile boolean appleDisplayInfo2Seen;
    private volatile boolean appleDisplayList;
    private long appleActiveDisplayId = -1;
    private volatile List<RemoteDisplay> remoteDisplays = java.util.Collections.emptyList();
    private volatile int buttonMask;
    private final FramebufferState framebuffer;
    private final EncodingRegistry encodings = new EncodingRegistry();
    private PixelFormat pixelFormat = PixelFormat.RGB565_LE;
    private DecodeContext decodeContext;
    private final FramebufferUpdateStats updateStats = new FramebufferUpdateStats();
    private long layoutGeneration;
    private final FramebufferRequestCoordinator requests;
    private final OperationIdentity.SessionIdentity sessionIdentity;
    private volatile FrameRefreshState refreshState = FrameRefreshState.CURRENT;
    private volatile ApplePushController applePush = new ApplePushController(false);
    private final AtomicBoolean pixelsSincePushSwitch = new AtomicBoolean();
    private final AtomicBoolean rectOutsideRegionSincePushSwitch = new AtomicBoolean();
    private final EncodingSwitchCoordinator encodingSwitch = new EncodingSwitchCoordinator();

    record FrameSize(int width, int height, long generation) { }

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
        this(host, port, username, password, authMode, listener, dialer, experiments, false);
    }

    RfbClient(String host, int port, String username, String password, AuthMode authMode,
              DesktopEvents listener, TcpDialer dialer, Predicate<TrafficExperiment> experiments,
              boolean resolutionDiagnostic) {
        this(host, port, username, password, authMode, listener, dialer, experiments, resolutionDiagnostic,
                new PixelResourceHandoff());
    }

    RfbClient(String host, int port, String username, String password, AuthMode authMode,
              DesktopEvents listener, TcpDialer dialer, Predicate<TrafficExperiment> experiments,
              boolean resolutionDiagnostic, PixelResourceHandoff pixelHandoff) {
        this.host = host;
        this.experiments = experiments;
        this.port = port;
        this.username = username == null || authMode == AuthMode.VNC_PASSWORD ? "" : username.trim();
        this.password = password == null ? "" : password;
        this.authMode = authMode;
        this.listener = listener;
        SessionMetrics provided = listener.metrics();
        metrics = provided == null ? new SessionMetrics(System::nanoTime) : provided;
        inputWire = new RfbInputWire(() -> output, metrics);
        FramePipelineProgress providedPipeline = listener.pipelineProgress();
        pipeline = providedPipeline == null ? new FramePipelineProgress(0L, System::nanoTime) : providedPipeline;
        var readerPixels = new ReaderFramebufferAccess(metrics, pipeline);
        framebuffer = readerPixels.framebuffer();
        sessionIdentity = listener.sessionIdentity();
        resolutions = new RfbResolution(sessionIdentity, listener,
                () -> !appleServer && allowsTrafficExperiment(TrafficExperiment.REMOTE_RESOLUTION));
        resizeRequests = new RfbResizeRequests(resolutions, sessionIdentity, resolutionDiagnostic, this::resizeState,
                task -> enqueueOutbound(task, false), writeLock, () -> output, framebuffer::generation, this::finish);
        requests = new FramebufferRequestCoordinator(timers,
                request -> enqueueOutbound(() -> sendNextRequest(request), false,
                        request.reason() == RefreshReason.INCREMENTAL ? Kind.INCREMENTAL_REFRESH : Kind.CONTROL), System::nanoTime,
                listener::onRecoveryRefreshEvent);
        this.dialer = dialer;
        displayRequests = new RfbDisplayRequests(sessionIdentity, pipeline, framebuffer::generation, writeLock,
                () -> output, this::displayAllowed, task -> enqueueOutbound(task, false), timers,
                error -> finish(error, TransportCloseReason.WATCHDOG), requests);
        var presentation = new FramebufferPresentation(framebuffer, listener, pipeline, metrics,
                () -> ready.get() && !closing, task -> timers.schedule(task, 48, TimeUnit.MILLISECONDS), pixelHandoff);
        pixelPlane = new JavaPixelDataPlane(readerPixels, presentation, listener, pipeline, metrics);
        backendSelector = new PixelBackendSelector(framebuffer, listener, pipeline, metrics, pixelHandoff, closed::get);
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
            WireInput in = openReceive(connection);
            output = new DataOutputStream(new BufferedOutputStream(progress.output(connection.getOutputStream()), 65536));
            synchronized (terminationLock) {
                if (closed.get()) return;
                authDeadline = timers.schedule(() -> {
                    if (!ready.get()) finish(new BusinessException(Code.CONNECTION_FAILED,
                            new java.net.SocketTimeoutException("Authentication deadline")), TransportCloseReason.AUTHENTICATION);
                }, 15, TimeUnit.SECONDS);
            }
            negotiate(in);
            username = password = "";
            authDeadline.cancel(false);
            if (!ready.get()) return;
            connection.setSoTimeout(0);
            activateReceive(in, connection);
            lastProtocol = System.nanoTime();
            pipeline.setServerPush(appleServer);
            pipeline.recordSocketState(progress.lastRead, progress.lastWrite,
                    readerWaitingSince(), progress.writingSince);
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
                if (prefetch != null) firstByteNs = -1; // read-ahead obscures response attribution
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
                        readerWaitingSince(), progress.writingSince);
                pipeline.recordProtocolMessageCompleted(pipeline.nowNs(), kind == 0);
                requests.endMessage(kind == 0, hadPixels);
                synchronized (messageBoundaryLock) {
                    inMessage = false;
                }
                queueEncodingAtBoundary();
            }
        } catch (BusinessException error) {
            finish(error, TransportCloseDiagnostics.protocolFailure(error));
        } catch (IOException error) {
            finish(new BusinessException(Code.CONNECTION_FAILED, error), TransportCloseReason.READER_IO);
        } catch (Exception error) {
            finish(new BusinessException(Code.INTERNAL_ERROR, error));
        } finally {
            close();
            retireReceive();
            encodings.closeAndRelease(pixelPlane::readerStopped);
            if (failure != null) listener.onError(failure);
            listener.onHealthChanged(ConnectionHealth.DISCONNECTED);
            listener.onDisconnected();
        }
    }

    private WireInput openReceive(Socket connection) throws IOException {
        receiveSocket = connection;
        var source = progress.input(connection.getInputStream());
        var channel = connection.getChannel();
        if ("PREFETCH".equals(System.getProperty("externalvnc.receive", "NIO"))) {
            prefetch = new BoundedReceiveInput(source);
            source = prefetch;
        }
        WireInput.DirectReader direct = channel == null || prefetch != null ? null : channel::read;
        var input = new WireInput(source, direct == null ? null : target -> progress.readDirect(direct, target));
        receive = input;
        return input;
    }

    private void activateReceive(WireInput input, Socket connection) {
        if (prefetch != null) prefetch.start();
        else if ("NATIVE".equals(System.getProperty("externalvnc.receive", "NIO"))) {
            nativeReceive = dialer.nativeReceive(connection, active::get);
            if (nativeReceive != null) {
                var reader = nativeReceive;
                input.activateDirect(target -> progress.readDirect(reader, target));
            } else input.activateDirect();
        } else input.activateDirect();
        listener.onDiagnostic(LogLevel.DEBUG, "NETWORK_RECEIVE",
                input.receiveSummary() + " native=" + (nativeReceive != null) + " prefetch=" + (prefetch != null));
    }

    private void retireReceive() {
        var ring = prefetch;
        if (ring != null) {
            ring.close();
            if (!ring.awaitStopped())
                listener.onDiagnostic(LogLevel.WARN, "NETWORK_RECEIVE", "Receive producer drain exceeded 1000ms");
        }
        if (nativeReceive != null) {
            nativeReceive.close();
            nativeReceive = null;
        }
        receiveSocket = null;
    }

    private long readerWaitingSince() {
        var ring = prefetch;
        return ring == null ? progress.readingSince : ring.waitingSince();
    }

    private void reportReceive(long now) {
        if (receive == null || now - lastReceiveReport < TimeUnit.SECONDS.toNanos(30)) return;
        lastReceiveReport = now;
        var ring = prefetch;
        listener.onDiagnostic(LogLevel.DEBUG, "NETWORK_RECEIVE",
                receive.receiveSummary() + (ring == null ? "" : ring.summary())
                        + " " + dialer.socketDiagnostics(receiveSocket));
    }

    private void negotiate(DataInputStream in) throws Exception {
        RfbHandshake.Result hs = RfbHandshake.execute(
                in, output, writeLock, authMode, username, password, listener);
        appleServer = hs.appleServer();
        pixelFormat = PixelFormat.forFastColor(fastColor);
        decodeContext = RectangleDecodeDispatcher.createContext(
                pixelFormat, framebuffer, appleServer, pipeline);
        pixelPlane = backendSelector.select(pixelPlane, decodeContext, hs.width(), hs.height());
        pixelPlane.register(encodings, decodeContext);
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
        listener.onDiagnostic(LogLevel.INFO, "CODEC",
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
        RecoveryRequestObservation.logClaim(listener, request);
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
        reportReceive(now);
        checkResolutionTimeout(now);
        if (!ready.get()) return;
        pipeline.recordSocketState(progress.lastRead, progress.lastWrite,
                readerWaitingSince(), progress.writingSince);
        var snapshot = new TransportHealthWatchdog.Progress(progress.lastRead, lastProtocol,
                readerWaitingSince(), progress.writingSince, messageSince, lastInteraction, waitingForSeedSince);
        TransportProgress ages = snapshot.ages(now, lastPixel, progress.lastWrite);
        listener.onTransportProgress(ages);
        boolean activeLargeMessage = BoundedMessageProgress.allowsTransportExtension(now, messageSince,
                progress.lastRead, readerWaitingSince(), pipeline.rectangleProgress());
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
        TransportHealthWatchdog.Decision next = health.check(now, snapshot,
                RecoveryRequestObservation.logAndOwnedFlush(listener, requests.recoveryObservation(now), framebuffer.generation()));
        if (next.requestProbe()) requests.offer(RefreshReason.HEALTH_PROBE, framebuffer.generation());
        else requests.clearHealthIntent();
        if (healthState != next.health()) {
            healthState = next.health();
            listener.onDiagnostic(LogLevel.INFO, "TRANSPORT_LIVENESS", "state=" + ages.liveness(healthState)
                    + " readAgeMs=" + ages.readAgeMs() + " protocolAgeMs=" + ages.protocolAgeMs()
                    + " writeAgeMs=" + ages.writeAgeMs() + " writeBlockedMs=" + ages.writeBlockedMs());
            listener.onHealthChanged(healthState);
        }
        if (next.health() == ConnectionHealth.STALLED) {
            setRefreshState(FrameRefreshState.STALLED);
            finish(new BusinessException(Code.TRANSPORT_STALLED), TransportCloseReason.WATCHDOG);
        }
    }

    void checkResolutionTimeout(long now) {
        resizeRequests.expire(now);
    }

    void checkApplePushDeadline(long now) {
        applyApplePushReceipt(applePush.checkDeadline(now), null);
        switch (requests.checkAppleFallback(now)) {
            case REQUEST_FULL -> requests.offer(RefreshReason.SUBSCRIPTION_REBIND, framebuffer.generation());
            case EXPIRED -> finish(new BusinessException(Code.TRANSPORT_STALLED), TransportCloseReason.WATCHDOG);
            default -> { }
        }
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
        PointerBounds next = PointerBounds.of(x, y, w, h);
        if (pointerBounds.equals(next)) return;
        resetPointerMotion();
        outbound.discardWheels();
        pointerBounds = next;
        int adjustedX = clampPointerX(cursorX), adjustedY = clampPointerY(cursorY);
        if (adjustedX != cursorX || adjustedY != cursorY) sendPointer(adjustedX, adjustedY, buttonMask);
    }

    private int clampPointerX(int x) {
        PointerBounds bounds = pointerBounds;
        return PointerBounds.clamp(x, bounds.x(), bounds.width(), width);
    }

    private int clampPointerY(int y) {
        PointerBounds bounds = pointerBounds;
        return PointerBounds.clamp(y, bounds.y(), bounds.height(), height);
    }

    @Override public boolean supportsRemoteResize() { return resolutions.supported(); }
    @Override public boolean supportsDisplaySwitch() { return appleDisplayList; }
    @Override public List<RemoteDisplay> getRemoteDisplays() { return remoteDisplays; }

    /** Apple Screen Sharing's SetDisplay message; null requests all displays combined. */
    @Override public boolean selectAppleDisplay(Long id) {
        return displayRequests.submitDirect(id);
    }

    @Override public boolean submitDisplaySwitch(DisplaySwitchCommand command) {
        return displayRequests.submit(command);
    }

    private boolean displayAllowed(Long id) {
        return ready.get() && !closing && appleDisplayList && applePush.allowsPrivateControl()
                && (id == null || remoteDisplays.stream().anyMatch(display -> display.id == id));
    }

    @Override public boolean requestDesktopResize(int width, int height) {
        return resizeRequests.requestDesktopResize(width, height);
    }

    @Override public RemoteResolution resolution() { return resizeRequests.resolution(); }

    @Override public ResolutionEvidence resolutionEvidence() { return resizeRequests.resolutionEvidence(); }

    @Override public boolean requestResolutionProbe(ResolutionEvidence consent, RemoteResolution.Size size) {
        return resizeRequests.requestProbe(consent, size);
    }

    @Override public boolean restoreResolutionProbe(ResolutionEvidence consent) {
        return resizeRequests.restoreProbe(consent);
    }

    @Override public boolean restoreDesktopResolution() { return resizeRequests.restoreDesktopResolution(); }

    private RfbResizeRequests.State resizeState() {
        return RfbResizeRequests.State.from(frameSize, ready.get() && !closing, appleServer,
                encodingSwitch.isInFlight() || (appleServer && !applePush.allowsPrivateControl()));
    }

    @Override public void resolutionFrameApplied(long generation, int w, int h) {
        resolutions.applied(generation, w, h);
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
        return ready.get() && !closing && pixelPlane.requestSnapshot(expectedGeneration, null);
    }

    @Override public boolean requestLocalFrameSnapshot(OperationIdentity identity) {
        return ready.get() && !closing && identity.session().equals(sessionIdentity)
                && pixelPlane.requestSnapshot(identity.frame().frameGeneration(), identity);
    }

    @Override public boolean supportsFrameCapture() { return pixelPlane.deferred(); }

    @Override public FrameCapture captureFrame(OperationIdentity.SessionIdentity expected, long generation, boolean baseline) {
        return expected.equals(sessionIdentity) ? captureFrame(generation, baseline) : null;
    }

    @Override public FrameCapture captureFrame(long generation, boolean baseline) {
        try {
            return pixelPlane.capture(generation, baseline);
        } catch (BusinessException error) {
            finish(error);
        } catch (OutOfMemoryError exhausted) {
            finish(new BusinessException(BusinessException.Code.FRAMEBUFFER_MEMORY_LIMIT, exhausted));
        }
        return null;
    }

    @Override public FrameDelivery captureDelivery(OperationIdentity.SessionIdentity expected, long generation,
                                                   long outputGeneration, boolean baseline) {
        if (!ready.get() || closing || !expected.equals(sessionIdentity)) return null;
        try {
            return pixelPlane.delivery(generation, outputGeneration, baseline);
        } catch (BusinessException error) {
            finish(error);
        } catch (OutOfMemoryError exhausted) {
            finish(new BusinessException(BusinessException.Code.FRAMEBUFFER_MEMORY_LIMIT, exhausted));
        }
        return null;
    }

    @Override public void trimFrameBuffers() { pixelPlane.trimBuffers(); }

    private void resize(int w, int h) throws IOException {
        long nextGeneration = pixelPlane.resize(w, h);
        framebuffer.lock();
        try {
            long now = System.nanoTime();
            synchronized (this) {
                width = w;
                height = h;
                frameSize = new FrameSize(w, h, nextGeneration);
                resetPointerMotion();
                outbound.discardWheels();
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
        long id = payload.activeDisplayId();
        // The display list can trigger selection, so report the active display first.
        listener.onAppleDisplayLayout(framebuffer.generation(), AppleDisplayProtocol.isCombinedDisplayId(id) ? null : id);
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
        boolean success = status == 0;
        boolean resized = success && (w != width || h != height);
        if (success) {
            AppleDisplayProtocol.validateLayout(layout, w, h);
            publishDisplays(layout.displays(), false);
            if (resized) resize(w, h);
        }
        resolutions.response(reason, status, layout, w, h, framebuffer.generation(), System.nanoTime());
        return resized;
    }

    private record UpdateOutcome(boolean needsResizeRefresh, boolean hadPixels, long generation, boolean first, int rectangles) { }

    private void afterFramebufferUpdate(UpdateOutcome outcome) {
        if (outcome.needsResizeRefresh()) requests.offer(RefreshReason.DESKTOP_RESIZE, framebuffer.generation());
        // A confirmed new geometry needs a single full refresh + stable
        // subscription rebind, not merely a tickle. First is per geometry.
        else if (appleServer && outcome.first() && outcome.generation() > 1)
            requests.offer(RefreshReason.SUBSCRIPTION_REBIND, outcome.generation());
        pixelPlane.updateFinished(outcome.generation(), outcome.first());
        updateStats.finish(listener, outcome.rectangles(), width, height);
    }

    /** Returns layout-change refresh flag and whether genuine pixel rectangles updated the framebuffer. */
    private UpdateOutcome readFramebufferUpdate(DataInputStream in, long firstByteNs, long decodeStart)
            throws IOException {
        in.readUnsignedByte(); // pad
        int count = in.readUnsignedShort();
        pixelPlane.begin();
        boolean parsed = false;
        try {
            boolean resized = false;
            var evidence = new FrameUpdateEvidence();
            boolean pixelMessageStarted = false;
            for (int i = 0; i < count; i++) {
                pixelPlane.rectangle(i);
                long geometry = in.readLong();
                int x = (int) (geometry >>> 48), y = (int) (geometry >>> 32) & 0xffff;
                int w = (int) (geometry >>> 16) & 0xffff, h = (int) geometry & 0xffff;
                int encoding = in.readInt();
                var metadata = readRectangleMetadata(in, encoding, x, y, w, h);
                if (metadata != RectangleMetadata.PIXELS) {
                    if (metadata == RectangleMetadata.CHANGED) {
                        updateStats.resized();
                        resized = true;
                    }
                    continue;
                }
                if (!pixelMessageStarted) {
                    pixelMessageStarted = true;
                    pipeline.recordMessageStarted(pipeline.nowNs());
                }
                decodeAndObserve(in, x, y, w, h, encoding, evidence);
            }
            var current = evidence.snapshot(framebuffer.generation());
            recordUpdateTiming(current, firstByteNs, decodeStart, count);
            var committed = pixelPlane.commit(current, this::beforePixelPublication);
            parsed = true;
            return new UpdateOutcome(resized && (!committed.published() || !pixelPlane.deferred() || !current.hasPixels()),
                    current.hasPixels(), committed.notifyGeneration(), committed.first(), count);
        } finally {
            pixelPlane.end(parsed);
        }
    }

    private void decodeAndObserve(DataInputStream in, int x, int y, int w, int h, int encoding,
                                  FrameUpdateEvidence evidence) throws IOException {
        EncodingCapabilities before = encodingSwitch.capabilities();
        DecodeResult result = RectangleDecodeDispatcher.decodePixelRectangle(
                in, x, y, w, h, encoding, appleServer, before.effectiveMode(), before,
                encodings, framebuffer, decodeContext, pipeline, metrics, listener);
        long verified = encodingSwitch.observeRectangle(encoding, result.updatesPixels());
        updateStats.pixelRectangle(encoding);
        if (encodingSwitch.capabilities() != before) {
            if (encoding == EncodingId.ARD_MVS && !before.observedArdMvs()) {
                listener.onDiagnostic(LogLevel.INFO, "MVS", "MVS first observed effect=" + result.effect());
            }
            publishEncodingCapabilities();
        }
        if (result.effect() == DecodeEffect.STATE_UPDATE && encoding == EncodingId.ARD_MVS) {
            pipeline.recordMvsStateUpdate(pipeline.nowNs());
        } else if (result.updatesPixels()) {
            pixelsSincePushSwitch.set(true);
            if (applePush.isOutsideRestrictedRegion(x, y, w, h)) rectOutsideRegionSincePushSwitch.set(true);
            long decodedAt = pipeline.nowNs();
            pipeline.recordValidPixelDecoded(decodedAt, !pixelPlane.commitDamageKnown(), encoding == EncodingId.ARD_MVS);
            evidence.observe(framebuffer.generation(), result.pixelCount(), decodedAt, verified, encoding == EncodingId.ARD_MVS);
            pixelPlane.mark(result, evidence.snapshot(framebuffer.generation()));
        }
    }

    private void recordUpdateTiming(FrameUpdateEvidence.Snapshot evidence, long firstByteNs, long decodeStart, int count) {
        long now = System.nanoTime();
        long elapsed = now - decodeStart;
        if (evidence.hasPixels()) {
            lastPixel = now;
            metrics.received(elapsed, firstByteNs, (int) Math.min(100, evidence.pixels() * 100 / ((long) width * height)));
        }
        listener.onFrameTiming(firstByteNs < 0 ? -1 : TimeUnit.NANOSECONDS.toMillis(firstByteNs),
                TimeUnit.NANOSECONDS.toMillis(elapsed), count);
        metrics.timings().updateParsed();
    }

    private void beforePixelPublication(FrameMetadata metadata) {
        long now = System.nanoTime();
        if (waitingForSeedSince != 0 && metadata.framebufferCompleteTrusted())
            lastTrustedSeed = new TrustedSeed(metadata.frameGeneration(), now);
        waitingForSeedSince = 0;
        if (metadata.pixelUpdateObserved()) onTrustedPixels(now);
        if (metadata.encodingObservationGeneration() > 0)
            encodingSwitch.onTargetFramePublished(metadata.encodingObservationGeneration(),
                    metadata.frameGeneration(), metadata.frameSequence(), now);
    }

    private enum RectangleMetadata {
        PIXELS, UNCHANGED, CHANGED;

        static RectangleMetadata geometry(boolean changed) {
            return changed ? CHANGED : UNCHANGED;
        }
    }

    private RectangleMetadata readRectangleMetadata(DataInputStream in, int encoding, int x, int y, int w, int h)
            throws IOException {
        if (encoding == EncodingId.DESKTOP_SIZE) return readDesktopSize(x, y, w, h);
        if (encoding == EncodingId.EXTENDED_DESKTOP_SIZE)
            return RectangleMetadata.geometry(readExtendedDesktopSize(in, x, y, w, h));
        if (encoding == EncodingId.POINTER_POS) return remotePointerPosition(x, y);
        if (!appleServer) return RectangleMetadata.PIXELS;
        return switch (encoding) {
            case EncodingId.ARD_DISPLAY_INFO -> RectangleMetadata.geometry(readAppleDisplayInfo(in));
            case EncodingId.ARD_DISPLAY_INFO_2 -> RectangleMetadata.geometry(readAppleDisplayInfo2(in, w, h));
            case EncodingId.ARD_CURSOR_POS -> remotePointerPosition(x, y);
            case EncodingId.ARD_CURSOR_ALPHA -> {
                in.readInt(); // Cursor ID. The viewer handles its own cursor.
                int length = in.readInt();
                if (length < 0 || length > 4 * 1024 * 1024) throw protocolError("Invalid Apple cursor length");
                skip(in, length);
                yield RectangleMetadata.UNCHANGED;
            }
            default -> RectangleMetadata.PIXELS;
        };
    }

    private synchronized RectangleMetadata remotePointerPosition(int x, int y) {
        // Positions carry no input sequence. Recent local motion wins over a potentially delayed echo.
        boolean recentLocal = lastLocalPointerNs != 0
                && System.nanoTime() - lastLocalPointerNs < TimeUnit.MILLISECONDS.toNanos(120);
        if (!recentLocal && !writingInput && !outbound.pending() && buttonMask == 0 && waitingForSeedSince == 0
                && x == clampPointerX(x) && y == clampPointerY(y) && (x != cursorX || y != cursorY)) {
            resetPointerMotion();
            cursorX = x;
            cursorY = y;
            listener.onPointerMoved(x, y, width, height);
        }
        return RectangleMetadata.UNCHANGED;
    }

    private RectangleMetadata readDesktopSize(int x, int y, int w, int h) throws IOException {
        if (x != 0 || y != 0) throw protocolError("Invalid DesktopSize");
        if (w == width && h == height) return RectangleMetadata.UNCHANGED;
        resize(w, h);
        resolutions.independentGeometry(framebuffer.generation());
        return RectangleMetadata.CHANGED;
    }

    private void onTrustedPixels(long now) {
        if (appleServer) requests.onTrustedAppleFallbackFrame(now);
        setRefreshState(FrameRefreshState.CURRENT);
    }

    private static BusinessException protocolError(String message) {
        return AppleDisplayProtocol.protocolError(message, null);
    }

    private static void skip(DataInputStream in, int count) throws IOException {
        AppleDisplayProtocol.skip(in, count);
    }

    /** Legacy VNC DES challenge-response, RFB SecurityType 2; password uses first 8 bytes. */
    public static byte[] encryptChallenge(byte[] challenge, String password) throws Exception {
        return RfbHandshake.encryptChallenge(challenge, password);
    }

    @FunctionalInterface interface OutboundTask {
        void run() throws IOException;
    }

    private boolean enqueueOutbound(OutboundTask task, boolean fatalOnRejection) {
        return enqueueOutbound(task, fatalOnRejection, Kind.CONTROL);
    }

    private boolean enqueueOutbound(OutboundTask task, boolean fatalOnRejection, Kind kind) {
        if (!ready.get() || closing) return false;
        InputResult result = outbound.offer(new Work(kind, 0, 0, 0, 0, 1,
                false, ignored -> task.run()), kind != Kind.INCREMENTAL_REFRESH);
        if (fatalOnRejection && result == InputResult.REJECTED && backlogScheduled.compareAndSet(false, true))
            timers.execute(this::signalBacklog);
        return result.accepted();
    }

    private void sendWork(Work work) {
        if (!ready.get()) return;
        long start = System.nanoTime();
        if (work.input()) inputWire.started(start - work.queuedAt);
        long readBefore = Math.max(lastProtocol, progress.lastRead);
        writingInput = work.input() || work.kind == Kind.CLEANUP;
        try {
            work.write.run(work.count);
            long sentAt = System.nanoTime();
            if (work.input()) inputWire.sent(sentAt - start, work.kind.wheel() ? work.count : 0);
            if (work.meaningful) {
                pipeline.recordMeaningfulInputSent(work.inputKind, pipeline.nowNs());
                if (readBefore == Math.max(lastProtocol, progress.lastRead)
                        && lastInteraction <= readBefore) {
                    lastInteraction = sentAt;
                    // Only a newly unanswered burst may re-arm. No periodic full
                    // refresh, extra socket writer, or synthetic user input.
                    offerAppleWakeRearm(sentAt, readBefore, work.inputKind == InputKind.KEY);
                }
            }
        } catch (IOException error) {
            finish(new BusinessException(Code.CONNECTION_FAILED, error), TransportCloseReason.WRITER_IO);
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
        if (result == InputResult.REJECTED && work.kind != Kind.MOVE && !work.kind.wheel()) signalBacklog();
        return result;
    }

    private synchronized void signalBacklog() {
        if (closing || !ready.get()) return;
        requestedFailure = new BusinessException(Code.INPUT_BACKLOG);
        listener.onDiagnostic(LogLevel.WARN, "INPUT_QUEUE", "Capacity reached while accepting ordered input");
        listener.onInputBacklog();
        closeAfterInput();
    }

    private Work pointer(Kind kind, int x, int y, int buttons, boolean meaningful, InputKind inputKind) {
        return new Work(kind, x, y, buttons, 0, 1, meaningful, inputKind,
                ignored -> inputWire.pointer(x, y, buttons));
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
        lastLocalPointerNs = System.nanoTime();
        cursorX = clampPointerX(x);
        cursorY = clampPointerY(y);
        listener.onPointerMoved(cursorX, cursorY, width, height);
    }

    @Override public synchronized void resetPointerMotion() { motionRemainderX = motionRemainderY = 0; }

    @Override public synchronized InputResult sendRelativeMove(float dx, float dy) {
        if (!ready.get() || closing) return InputResult.CLOSED;
        float accumulatedX = dx + motionRemainderX, accumulatedY = dy + motionRemainderY;
        int wholeX = Math.round(accumulatedX), wholeY = Math.round(accumulatedY);
        motionRemainderX = accumulatedX - wholeX;
        motionRemainderY = accumulatedY - wholeY;
        if (wholeX == 0 && wholeY == 0) return InputResult.IGNORED;
        return sendAbsoluteMove(PointerBounds.advance(cursorX, wholeX), PointerBounds.advance(cursorY, wholeY));
    }

    @Override public synchronized InputResult sendAbsoluteMove(int x, int y) {
        if (!ready.get() || closing) return InputResult.CLOSED;
        updateCursor(x, y);
        boolean dragging = buttonMask != 0;
        return submit(pointer(Kind.MOVE, cursorX, cursorY, buttonMask,
                dragging, dragging ? InputKind.DRAG : InputKind.NONE), false);
    }

    @Override public synchronized InputResult click(int button) {
        lastLocalPointerNs = System.nanoTime();
        int atX = cursorX, atY = cursorY, previous = buttonMask;
        return submit(new Work(Kind.INPUT, atX, atY, previous, 0, 1, true, InputKind.CLICK,
                ignored -> inputWire.pulses(atX, atY, previous, button, 1)), false);
    }

    @Override public synchronized InputResult scrollSteps(boolean up, int count) {
        return scrollSteps(Kind.WHEEL, up, count);
    }

    @Override public synchronized InputResult touchpadScrollSteps(boolean up, int count) {
        return scrollSteps(Kind.TOUCHPAD_WHEEL, up, count);
    }

    @Override public void discardScroll(boolean touchpad) {
        outbound.discardWheel(touchpad ? Kind.TOUCHPAD_WHEEL : Kind.WHEEL);
    }

    private InputResult scrollSteps(Kind kind, boolean up, int count) {
        if (count <= 0) return InputResult.IGNORED;
        int atX = cursorX, atY = cursorY, previous = buttonMask, wheel = up ? 8 : 16;
        return submit(new Work(kind, atX, atY, previous, wheel, count, true,
                kind == Kind.TOUCHPAD_WHEEL ? InputKind.TOUCHPAD_WHEEL : InputKind.WHEEL,
                merged -> inputWire.pulses(atX, atY, previous, wheel, merged)), false);
    }

    private void offerAppleWakeRearm(long now, long inbound, boolean key) {
        if (!appleServer || waitingForSeedSince != 0) return;
        TrustedSeed seed = lastTrustedSeed;
        long generation = framebuffer.generation();
        if (seed != null && seed.generation() == generation
                && wakeRearm.shouldRearm(now, inbound, seed.atNs(), generation, key))
            requests.offer(RefreshReason.APPLE_REARM, generation);
    }

    /** Enter release during initial trusted geometry is a bounded login hint,
     * not a claim that a password was entered or that macOS has unlocked. */
    private void offerAppleLoginSubmitRearm() {
        if (!appleServer || waitingForSeedSince != 0) return;
        TrustedSeed seed = lastTrustedSeed;
        long generation = framebuffer.generation();
        if (seed != null && seed.generation() == generation
                && wakeRearm.shouldRearmAfterLoginSubmit(System.nanoTime(), seed.atNs(), generation))
            requests.offer(RefreshReason.APPLE_REARM, generation);
    }

    @Override public synchronized InputResult sendKey(int keysym, boolean pressed) {
        boolean pulse = appleServer && pressed && keysDown.repeatPulse(keysym);
        return keysDown.send(keysym, pressed, (wire, down) -> submit(
                new Work(Kind.INPUT, 0, 0, 0, 0, 1, true, InputKind.KEY,
                        ignored -> {
                            inputWire.key(wire, down, pulse);
                            if (!down && wire == 0xff0d) offerAppleLoginSubmitRearm();
                        }), !down));
    }

    @Override public synchronized void releaseInput() {
        if (closing || !ready.get()) return;
        resetPointerMotion();
        outbound.discardWheels();
        if (keysDown.isEmpty() && buttonMask == 0) return;
        if (queueRelease(false)) clearInput();
        else signalBacklog();
    }

    private boolean queueRelease(boolean end) {
        List<Integer> keys = keysDown.snapshot();
        int x = cursorX, y = cursorY, buttons = buttonMask;
        return outbound.offer(new Work(end ? Kind.CLEANUP : Kind.CONTROL, x, y, buttons, 0, 1,
                false, ignored -> {
                    if (buttons != 0) inputWire.pointer(x, y, 0);
                    for (int key : keys) inputWire.key(key, false);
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
        outbound.discardWheels();
        if (ready.get() && queueRelease(true)) {
            clearInput();
            synchronized (terminationLock) {
                if (!closed.get()) closeDeadline = timers.schedule(this::close, 500, TimeUnit.MILLISECONDS);
            }
        } else close();
    }

    @Override public void close() { finish(null); }

    @Override public void closeWithReason(TransportCloseReason reason, boolean graceful) {
        closeRequested = reason;
        if (graceful) closeAfterInput();
        else close();
    }

    private void finish(BusinessException error) { finish(error, closeRequested); }

    // Never hold a writer or input lock while cancelling a blocked socket.
    private void finish(BusinessException error, TransportCloseReason reason) {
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
        pixelPlane.close();
        dialer.close();
        encodingSwitch.transportClosed(System.nanoTime());
        requests.stop();
        outbound.stop();
        writer.shutdownNow();
        TransportCloseDiagnostics.record(listener, progress, failure, reason, closeRequested);
        if (inputWire.held() || writingInput)
            listener.onDiagnostic(LogLevel.WARN, "INPUT_QUEUE", "Remote input release could not be confirmed");
    }
}
