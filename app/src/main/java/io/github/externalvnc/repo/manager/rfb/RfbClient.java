package io.github.externalvnc.repo.manager.rfb;

import io.github.externalvnc.common.AuthMode;
import io.github.externalvnc.common.RemoteDisplay;
import io.github.externalvnc.common.FrameRegion;
import io.github.externalvnc.common.FrameRefreshState;
import io.github.externalvnc.common.DesktopEvents;
import io.github.externalvnc.common.EndpointFamily;
import io.github.externalvnc.common.SessionMetrics;

import io.github.externalvnc.repo.RemoteConnection;
import io.github.externalvnc.common.BusinessException;
import io.github.externalvnc.common.BusinessException.Code;
import io.github.externalvnc.common.LogLevel;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.net.Inet6Address;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.locks.LockSupport;
import java.util.zip.Inflater;
import java.util.zip.DataFormatException;
import javax.crypto.Cipher;
import javax.crypto.spec.SecretKeySpec;

/**
 * Minimal pure-Java open-source RFB/VNC client (RFC 6143).
 * Security: VncAuth/None/Apple DH (type 30). Encodings: zlib, Raw, CopyRect, DesktopSize,
 * ExtendedDesktopSize (when the server offers it).
 * No TLS or session-wide encryption; use a trusted encrypted tunnel.
 */
public final class RfbClient implements RemoteConnection {
    private static final int MAX_PIXELS = 16_777_216;
    private static final long FRAME_IDLE_NS = TimeUnit.SECONDS.toNanos(5);
    private static final long REFRESH_TIMEOUT_NS = TimeUnit.SECONDS.toNanos(8);
    private final String host, username, password;
    private final AuthMode authMode;
    private final int port;
    private final DesktopEvents listener;
    private final TcpDialer dialer;
    private final SessionMetrics metrics;
    private final SocketProgress progress;
    private final Object writeLock = new Object();
    private final AtomicBoolean active = new AtomicBoolean();
    private final AtomicBoolean ready = new AtomicBoolean();
    private final AtomicBoolean closed = new AtomicBoolean();
    private static final ScheduledThreadPoolExecutor timers = new ScheduledThreadPoolExecutor(1, task -> {
        Thread thread = new Thread(task, "rfb-timers");
        thread.setDaemon(true);
        return thread;
    });
    static {
        timers.setRemoveOnCancelPolicy(true);
    }
    private static final class Motion {
        int x, y;
        final int buttons;
        Motion(int buttons) { this.buttons = buttons; }
    }
    private Motion pendingMotion;
    private final Set<Integer> keysDown = ConcurrentHashMap.newKeySet();
    /** Every interactive write runs here, never on Android's main thread. */
    private final ExecutorService outbound = Executors.newSingleThreadExecutor(task -> {
        Thread thread = new Thread(task, "rfb-outbound");
        thread.setDaemon(true);
        return thread;
    });
    private BusinessException failure;
    private volatile DataOutputStream output;
    private volatile int width, height, cursorX, cursorY;
    private volatile FrameSize frameSize;
    private volatile int pointerViewX, pointerViewY, pointerViewW, pointerViewH;
    private float motionRemainderX, motionRemainderY;
    private volatile int targetFps = 30;
    private volatile boolean fastColor = true;
    private volatile boolean extendedDesktopSize;
    private volatile boolean appleServer;
    private volatile boolean appleDisplayInfo2Seen;
    private volatile boolean appleDisplayList;
    private long appleActiveDisplayId = -1;
    private volatile List<RemoteDisplay> remoteDisplays = java.util.Collections.emptyList();
    private volatile int primaryScreenId;
    private volatile int buttonMask;
    private int[] pixels;
    private final Inflater zlibInflater = new Inflater();
    private byte[] compressedScratch = new byte[0];
    private byte[] decodedScratch = new byte[0];
    private int framebufferUpdates;
    private volatile long lastUpdateRequestNanos;
    private final Object refreshLock = new Object();
    private long lastPixelsNanos, refreshQueuedNanos, pixelFrames;
    private boolean fullRefreshQueued, refreshWritten, appleSubscriptionQueued;
    private FrameRefreshState refreshState = FrameRefreshState.CURRENT;
    private ScheduledFuture<?> frameMonitor;

    private record FrameSize(int width, int height) { }
    private enum RefreshReason { INITIAL, MANUAL, IDLE, LAYOUT, WAKE }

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
        progress = new SocketProgress(metrics, System::nanoTime);
    }

    public void runBlocking() {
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
            connection.setSoTimeout(15000); // Avoid hanging forever during authentication.
            DataInputStream in = new DataInputStream(new BufferedInputStream(progress.input(connection.getInputStream()), 65536));
            output = new DataOutputStream(new BufferedOutputStream(progress.output(connection.getOutputStream()), 65536));
            negotiate(in);
            connection.setSoTimeout(0);
            while (active.get()) {
                long requestWaitStart = System.nanoTime();
                int kind = in.readUnsignedByte();
                switch (kind) {
                    case 0:
                        // DesktopSize invalidates the local pixel buffer. Ask for a full
                        // repaint rather than waiting for incremental damage that may never arrive.
                        long decodeStart = System.nanoTime();
                        if (readFramebufferUpdate(in, decodeStart - requestWaitStart, decodeStart)) {
                            queueFullRefresh(RefreshReason.LAYOUT);
                        } else if (!appleServer) {
                            paceFrameRequests();
                            requestUpdate(true);
                        }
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
                        if (readAppleDisplayInfo2(in, 0, 0)) queueFullRefresh(RefreshReason.LAYOUT);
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
                            if (state == 4) queueAppleSubscription(); // Tickle after the screen goes idle.
                            if (state == 6) queueFullRefresh(RefreshReason.WAKE);
                        } else skip(in, size);
                        break;
                    default: throw protocolError("Unsupported RFB message " + kind);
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
            zlibInflater.end();
            if (failure != null) listener.onError(failure);
            listener.onDisconnected();
        }
    }

    private void negotiate(DataInputStream in) throws Exception {
        byte[] greeting = new byte[12];
        in.readFully(greeting);
        String protocol = new String(greeting, StandardCharsets.US_ASCII);
        if (!protocol.startsWith("RFB 003.") || greeting[11] != '\n')
            throw new BusinessException(Code.PROTOCOL_ERROR);
        for (int i = 8; i < 11; i++) {
            if (greeting[i] < '0' || greeting[i] > '9')
                throw new BusinessException(Code.PROTOCOL_ERROR);
        }
        int remoteMinor = Integer.parseInt(protocol.substring(8, 11));
        appleServer = remoteMinor == 889;
        int minor = remoteMinor >= 8 ? 8 : remoteMinor >= 7 ? 7 : 3;
        listener.onDiagnostic(LogLevel.DEBUG, "RFB greeting=" + protocol.trim() + " negotiated=3." + minor);
        write(String.format(java.util.Locale.ROOT, "RFB 003.%03d\n", minor)
                .getBytes(StandardCharsets.US_ASCII));

        int security;
        if (minor == 3) {
            security = in.readInt();
            listener.onDiagnostic(LogLevel.DEBUG, "RFB 3.3 server security=" + security);
            if (security == 0) throw new BusinessException(Code.AUTH_REJECTED);
        } else {
            int count = in.readUnsignedByte();
            if (count == 0) throw new BusinessException(Code.AUTH_REJECTED);
            if (count > 64) throw protocolError("Invalid security type count=" + count);
            int[] offeredTypes = new int[count];
            boolean allowNone = false, allowVnc = false, allowMac = false;
            for (int i = 0; i < count; i++) {
                int offered = in.readUnsignedByte();
                offeredTypes[i] = offered;
                if (offered == 1) allowNone = true;
                if (offered == 2) allowVnc = true;
                if (offered == 30) allowMac = true;
            }
            listener.onDiagnostic(LogLevel.DEBUG, "Server security types=" + Arrays.toString(offeredTypes));
            security = selectSecurity(allowNone, allowVnc, allowMac);
        }
        AuthMode selectedMode = switch (security) {
            case 1 -> AuthMode.AUTO;
            case 2 -> AuthMode.VNC_PASSWORD;
            case 30 -> authMode == AuthMode.MAC_CBC_COMPAT ? authMode : AuthMode.MAC_ACCOUNT;
            default -> throw new BusinessException(Code.AUTH_UNSUPPORTED);
        };
        if ((authMode != AuthMode.AUTO && authMode != selectedMode)
                || (security == 1 && (!username.isEmpty() || !password.isEmpty())))
            throw new BusinessException(Code.AUTH_UNSUPPORTED);
        selectedMode.requireCredentials(username, password, BusinessException.AuthPhase.NEGOTIATION);
        listener.onDiagnostic(LogLevel.DEBUG, "Selected security type=" + security + " mode=" + selectedMode);
        if (minor != 3) {
            synchronized (writeLock) { output.writeByte(security); output.flush(); }
        }
        if (security == 2) {
            byte[] challenge = new byte[16];
            in.readFully(challenge);
            write(encryptChallenge(challenge, password));
        } else if (security == 30) {
            AppleDhAuth.authenticate(in, output, username, password,
                    authMode == AuthMode.MAC_CBC_COMPAT);
        }
        // SecurityResult is mandatory for authenticated types and RFB 3.8.
        if (security == 2 || security == 30 || minor == 8) {
            int result = in.readInt();
            if (result != 0) {
                // The peer's optional reason is untrusted and the rejected session is closing.
                throw BusinessException.authRejected(selectedMode);
            }
            listener.onDiagnostic(LogLevel.DEBUG, "SecurityResult=0");
        }

        synchronized (writeLock) { output.writeByte(1); output.flush(); } // share desktop
        int fbW = in.readUnsignedShort(), fbH = in.readUnsignedShort();
        byte[] serverPixelFormat = new byte[16];
        in.readFully(serverPixelFormat);
        int nameLen = in.readInt();
        if (nameLen < 0 || nameLen > 1048576) throw protocolError("Invalid desktop name length");
        byte[] name = new byte[nameLen];
        in.readFully(name);
        resize(fbW, fbH);
        setPixelFormat();
        setEncodings();
        if (security == 30) {
            // macOS defaults third-party viewers to observe-only. SetMode requests
            // input control; without this message mouse/keyboard events are ignored.
            synchronized (writeLock) {
                output.write(new byte[]{10, 0, 0, 1});
                output.flush();
            }
            listener.onDiagnostic(LogLevel.DEBUG, "Apple SetMode control request sent (0a 00 00 01)");
        }
        if (!startFrameUpdates()) return;
        listener.onDiagnostic(LogLevel.INFO, "ServerInit desktop=" + width + "x" + height + " (connected)");
        listener.onConnected(new String(name, StandardCharsets.UTF_8), width, height);
        listener.onPointerMoved(cursorX, cursorY, width, height);
    }

    private int selectSecurity(boolean allowNone, boolean allowVnc, boolean allowMac) {
        if (authMode.requiresUsername() && allowMac) return 30;
        if (authMode == AuthMode.VNC_PASSWORD && allowVnc) return 2;
        if (authMode == AuthMode.AUTO) {
            if (!username.isEmpty() && allowMac) return 30;
            if (!password.isEmpty() && allowVnc) return 2;
            if (username.isEmpty() && password.isEmpty() && allowNone) return 1;
            if (allowMac) return 30;
            if (allowVnc) return 2;
        }
        throw new BusinessException(Code.AUTH_UNSUPPORTED);
    }

    private void setPixelFormat() throws IOException {
        synchronized (writeLock) {
            output.writeByte(0); output.write(new byte[3]);
            output.writeByte(fastColor ? 16 : 32);
            output.writeByte(fastColor ? 16 : 24); // bpp, depth
            output.writeByte(0); output.writeByte(1); // LE, true colour
            output.writeShort(fastColor ? 31 : 255);
            output.writeShort(fastColor ? 63 : 255);
            output.writeShort(fastColor ? 31 : 255);
            output.writeByte(fastColor ? 11 : 16);
            output.writeByte(fastColor ? 5 : 8);
            output.writeByte(0); // R G B shift
            output.write(new byte[3]);
            output.flush();
        }
        listener.onDiagnostic(LogLevel.DEBUG, "Requested pixel format: "
                + (fastColor ? "16bpp RGB565 fast" : "32bpp RGB888 full color"));
    }

    /** Set before runBlocking(); changing the wire format during a session is unsafe. */
    public void setFastColor(boolean enabled) {
        if (ready.get()) throw new IllegalStateException("Pixel format can only change before connect");
        fastColor = enabled;
    }

    private void setEncodings() throws IOException {
        synchronized (writeLock) {
            // macOS supports zlib (6). Prefer compressed rectangles to uncompressed Raw.
            output.writeByte(2); output.writeByte(0); output.writeShort(appleServer ? 7 : 5);
            output.writeInt(6); output.writeInt(1); output.writeInt(0); output.writeInt(-223);
            output.writeInt(-308); // ExtendedDesktopSize: server must advertise before client resizes.
            if (appleServer) {
                output.writeInt(1101); // Apple DisplayInfo: monitor IDs and sizes.
                output.writeInt(1105); // Apple DisplayInfo2: layout and framebuffer positions.
            }
            output.flush();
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
            lastUpdateRequestNanos = System.nanoTime();
            return size;
        }
    }

    /** Apple AutoFBUpdate, using the server's default push interval. */
    private void writeAppleSubscription(FrameSize size) throws IOException {
        output.writeByte(0x09);
        output.writeByte(0);
        output.writeShort(1);
        output.writeInt(0);
        output.writeShort(0);
        output.writeShort(0);
        output.writeShort(size.width);
        output.writeShort(size.height);
    }

    private synchronized boolean startFrameUpdates() {
        if (closed.get()) return false;
        lastPixelsNanos = System.nanoTime();
        ready.set(true);
        if (!enqueueOutbound(() -> sendFullRefresh(RefreshReason.INITIAL, 0))) return false;
        frameMonitor = timers.scheduleWithFixedDelay(this::checkFrameProgress, 250, 250, TimeUnit.MILLISECONDS);
        return true;
    }

    private void checkFrameProgress() {
        synchronized (refreshLock) {
            if (!ready.get()) return;
            long now = System.nanoTime();
            if (refreshState == FrameRefreshState.REFRESHING && now - refreshQueuedNanos >= REFRESH_TIMEOUT_NS) {
                listener.onDiagnostic(LogLevel.WARN, "Frame update timed out requestWritten=" + refreshWritten
                        + " lastPixelFrame=" + pixelFrames);
                setRefreshState(FrameRefreshState.STALLED);
            } else if (refreshState == FrameRefreshState.CURRENT && now - lastPixelsNanos >= FRAME_IDLE_NS) {
                queueFullRefresh(RefreshReason.IDLE);
            }
        }
    }

    private boolean queueFullRefresh(RefreshReason reason) {
        synchronized (refreshLock) {
            if (!ready.get()) return false;
            if (fullRefreshQueued) return true;
            boolean newAttempt = refreshState == FrameRefreshState.CURRENT || reason == RefreshReason.MANUAL;
            long queuedAt = newAttempt ? System.nanoTime() : refreshQueuedNanos;
            fullRefreshQueued = true;
            if (!enqueueOutbound(() -> {
                synchronized (refreshLock) { fullRefreshQueued = false; }
                sendFullRefresh(reason, queuedAt);
            })) {
                fullRefreshQueued = false;
                return false;
            }
            if (newAttempt) {
                refreshQueuedNanos = queuedAt;
                refreshWritten = false;
                setRefreshState(FrameRefreshState.REFRESHING);
            }
            return true;
        }
    }

    private void sendFullRefresh(RefreshReason reason, long queuedAt) throws IOException {
        long afterFrame;
        synchronized (refreshLock) { afterFrame = pixelFrames; }
        FrameSize size = requestUpdate(false);
        synchronized (refreshLock) {
            if (queuedAt != 0 && refreshQueuedNanos == queuedAt) refreshWritten = true;
        }
        listener.onDiagnostic(LogLevel.DEBUG, "Full frame request sent reason=" + reason + " afterPixelFrame="
                + afterFrame + " size=" + size.width + "x" + size.height + " applePush=" + appleServer);
    }

    private void queueAppleSubscription() {
        synchronized (refreshLock) {
            if (fullRefreshQueued || appleSubscriptionQueued) return;
            appleSubscriptionQueued = true;
            if (!enqueueOutbound(() -> {
                try {
                    synchronized (writeLock) {
                        writeAppleSubscription(frameSize);
                        output.flush();
                    }
                    listener.onDiagnostic(LogLevel.DEBUG, "Apple framebuffer subscription renewed");
                } finally {
                    synchronized (refreshLock) { appleSubscriptionQueued = false; }
                }
            })) appleSubscriptionQueued = false;
        }
    }

    private long recordPixelFrame() {
        synchronized (refreshLock) {
            lastPixelsNanos = System.nanoTime();
            if (refreshState != FrameRefreshState.CURRENT)
                listener.onDiagnostic(LogLevel.DEBUG, "Frame updates resumed pixelFrame=" + (pixelFrames + 1));
            setRefreshState(FrameRefreshState.CURRENT);
            return ++pixelFrames;
        }
    }

    private void setRefreshState(FrameRefreshState next) {
        if (refreshState == next) return;
        refreshState = next;
        listener.onFrameRefreshState(next);
    }

    private void paceFrameRequests() {
        long interval = 1_000_000_000L / targetFps;
        long remaining = interval - (System.nanoTime() - lastUpdateRequestNanos);
        if (remaining > 0 && remaining <= interval) LockSupport.parkNanos(remaining);
    }

    public void setTargetFps(int fps) {
        if (fps != 30 && fps != 60 && fps != 90)
            throw new IllegalArgumentException("FPS must be 30, 60 or 90");
        targetFps = fps;
        listener.onDiagnostic(LogLevel.DEBUG, "Target frame request rate=" + fps + " FPS (server/network may be slower)");
    }

    public int getTargetFps() { return targetFps; }
    public int getFramebufferWidth() { return width; }
    public int getFramebufferHeight() { return height; }
    public int getInteractionWidth() { return width == 0 ? 0 : clampPointerX(width - 1) - clampPointerX(0) + 1; }
    public int getInteractionHeight() { return height == 0 ? 0 : clampPointerY(height - 1) - clampPointerY(0) + 1; }

    /** Limit pointer activity to the locally selected rectangle of a combined framebuffer. */
    public synchronized void setPointerViewport(int x, int y, int w, int h) {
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

    public boolean supportsRemoteResize() { return extendedDesktopSize; }
    public boolean supportsDisplaySwitch() { return appleDisplayList; }
    public List<RemoteDisplay> getRemoteDisplays() { return remoteDisplays; }

    /** Apple Screen Sharing's SetDisplay message; null requests all displays combined. */
    public boolean selectAppleDisplay(Long id) {
        if (!appleDisplayList || !appleServer) return false;
        if (id != null) {
            boolean found = false;
            for (RemoteDisplay display : remoteDisplays) if (display.id == id) found = true;
            if (!found) return false;
        }
        return enqueueOutbound(() -> {
            synchronized (writeLock) {
                output.writeByte(0x0d);
                output.writeByte(id == null ? 1 : 0);
                output.writeShort(0);
                output.writeInt(id == null ? 0 : (int) (long) id);
                output.flush();
            }
            listener.onDiagnostic(LogLevel.DEBUG, "Apple SetDisplay " + (id == null ? "all" : Long.toString(id)));
            queueFullRefresh(RefreshReason.LAYOUT);
        });
    }

    /** This changes the Mac desktop only if its VNC server advertised RFB ExtendedDesktopSize. */
    public boolean requestDesktopResize(int requestedWidth, int requestedHeight) {
        if (requestedWidth < 1 || requestedHeight < 1
                || (long) requestedWidth * requestedHeight > MAX_PIXELS
                || requestedWidth > 65535 || requestedHeight > 65535
                || !extendedDesktopSize || remoteDisplays.size() > 1) return false;
        return enqueueOutbound(() -> {
            synchronized (writeLock) {
                output.writeByte(251); // SetDesktopSize
                output.writeByte(0);
                output.writeShort(requestedWidth);
                output.writeShort(requestedHeight);
                output.writeByte(1); // one screen
                output.write(new byte[1 + 2]);
                output.writeInt(primaryScreenId); // server-advertised screen id
                output.writeShort(0); output.writeShort(0);
                output.writeShort(requestedWidth); output.writeShort(requestedHeight);
                output.writeInt(0); // flags
                output.flush();
            }
            listener.onDiagnostic(LogLevel.DEBUG, "SetDesktopSize request " + requestedWidth + "x" + requestedHeight);
        });
    }

    /** Manually request a full screen update if the server sent a blank/incomplete frame. */
    public boolean requestFullRefresh() {
        return queueFullRefresh(RefreshReason.MANUAL);
    }

    private synchronized void resize(int w, int h) throws IOException {
        if (w < 1 || h < 1 || (long) w * h > MAX_PIXELS)
            throw protocolError("Invalid framebuffer " + w + "x" + h);
        width = w; height = h;
        pixels = new int[w * h];
        frameSize = new FrameSize(w, h);
        cursorX = clampPointerX(w / 2);
        cursorY = clampPointerY(h / 2);
        listener.onPointerMoved(cursorX, cursorY, w, h);
    }

    private static boolean equalDisplays(List<RemoteDisplay> old, List<RemoteDisplay> next) {
        if (old.size() != next.size()) return false;
        for (int i = 0; i < old.size(); i++) {
            RemoteDisplay a = old.get(i), b = next.get(i);
            if (a.id != b.id || a.x != b.x || a.y != b.y || a.width != b.width
                    || a.height != b.height || a.primary != b.primary) return false;
        }
        return true;
    }

    private boolean publishDisplays(List<RemoteDisplay> displays, boolean apple) {
        if (displays.isEmpty()) return false;
        if (!apple && appleDisplayList) return false; // Apple metadata has more useful IDs.
        if (equalDisplays(remoteDisplays, displays) && appleDisplayList == apple) return false;
        remoteDisplays = java.util.Collections.unmodifiableList(new ArrayList<>(displays));
        appleDisplayList = apple;
        listener.onDiagnostic(LogLevel.INFO, "Remote display layout: " + displays.size()
                + " screen(s), Apple switching=" + apple);
        listener.onRemoteDisplaysChanged(remoteDisplays, apple);
        return true;
    }

    /** Apple's optional DisplayInfo pseudo-rectangle (1101), independent of ExtendedDesktopSize. */
    private boolean readAppleDisplayInfo(DataInputStream in) throws IOException {
        int fbWidth = in.readUnsignedShort(), fbHeight = in.readUnsignedShort();
        int count = in.readUnsignedShort();
        in.readUnsignedShort(); // flags
        if (count > 16) throw protocolError("Invalid Apple display count " + count);
        List<RemoteDisplay> screens = new ArrayList<>();
        for (int n = 0; n < count; n++) {
            long id = in.readInt() & 0xffffffffL;
            int w = in.readUnsignedShort(), h = in.readUnsignedShort();
            skip(in, 20); // magic (4) and pixel format (16)
            if (w > 0 && h > 0) screens.add(new RemoteDisplay(id, 0, 0, w, h, n == 0));
        }
        boolean resized = fbWidth > 0 && fbHeight > 0 && (fbWidth != width || fbHeight != height);
        if (resized) resize(fbWidth, fbHeight);
        boolean layoutChanged = !appleDisplayInfo2Seen && publishDisplays(screens, true);
        return resized || layoutChanged;
    }

    /** Apple DisplayInfo2 (1105 rectangle / 0x51 message): size-prefixed payload. */
    private boolean readAppleDisplayInfo2(DataInputStream in, int rectWidth, int rectHeight) throws IOException {
        int size = in.readUnsignedShort();
        if (size < 20 || size > 4096) throw protocolError("Invalid Apple display info length=" + size);
        byte[] data = new byte[size];
        in.readFully(data);
        java.nio.ByteBuffer buf = java.nio.ByteBuffer.wrap(data)
                .order(java.nio.ByteOrder.BIG_ENDIAN);
        int fbWidth = buf.getShort(6) & 0xffff, fbHeight = buf.getShort(8) & 0xffff;
        if (rectWidth > 0 && rectHeight > 0) {
            fbWidth = rectWidth;
            fbHeight = rectHeight;
        }
        long activeDisplay = buf.getInt(10) & 0xffffffffL;
        int count = buf.getShort(18) & 0xffff;
        if (count > 16 || size < 20 + count * 56)
            throw protocolError("Invalid Apple display info layout=" + count);
        List<RemoteDisplay> screens = new ArrayList<>();
        for (int n = 0; n < count; n++) {
            int at = 20 + n * 56;
            long id = buf.getInt(at + 16) & 0xffffffffL;
            int top = buf.getShort(at + 28), left = buf.getShort(at + 30);
            int bottom = buf.getShort(at + 32), right = buf.getShort(at + 34);
            boolean primary = (buf.getInt(at + 36) & 1) != 0;
            if (right > left && bottom > top)
                screens.add(new RemoteDisplay(id, left, top,
                        right - left, bottom - top, primary));
        }
        boolean firstDisplayInfo2 = !appleDisplayInfo2Seen;
        boolean switched = !firstDisplayInfo2 && activeDisplay != appleActiveDisplayId;
        boolean resized = fbWidth > 0 && fbHeight > 0 && (fbWidth != width || fbHeight != height);
        if (resized || switched) resize(resized ? fbWidth : width, resized ? fbHeight : height);
        appleActiveDisplayId = activeDisplay;
        appleDisplayInfo2Seen = true;
        boolean layoutChanged = publishDisplays(screens, true);
        if (switched || resized)
            listener.onDiagnostic(LogLevel.DEBUG, "Apple framebuffer changed activeDisplay=" + activeDisplay
                    + " size=" + width + "x" + height);
        return firstDisplayInfo2 || switched || resized || layoutChanged;
    }

    private FrameRegion snapshotRegion(int x, int y, int w, int h) {
        int[] copy = new int[w * h];
        for (int row = 0; row < h; row++)
            System.arraycopy(pixels, (y + row) * width + x, copy, row * w, w);
        return new FrameRegion(x, y, w, h, copy);
    }

    private int bytesPerPixel() { return fastColor ? 2 : 4; }

    private int decodePixel(byte[] bytes, int at) {
        if (fastColor) {
            int value = (bytes[at] & 255) | ((bytes[at + 1] & 255) << 8);
            return decodeRgb565(value);
        }
        return 0xff000000 | ((bytes[at + 2] & 255) << 16)
                | ((bytes[at + 1] & 255) << 8) | (bytes[at] & 255);
    }

    static int decodeRgb565(int value) {
        int r = (value >>> 11) & 31, g = (value >>> 5) & 63, b = value & 31;
        return 0xff000000 | (((r << 3) | (r >>> 2)) << 16)
                | (((g << 2) | (g >>> 4)) << 8) | ((b << 3) | (b >>> 2));
    }

    private void readZlibRegion(DataInputStream in, int x, int y, int w, int h) throws IOException {
        int compressedLength = in.readInt();
        int stride = bytesPerPixel();
        long maximum = (long) w * h * stride + 65536;
        if (compressedLength < 1 || compressedLength > maximum)
            throw protocolError("Invalid zlib rectangle size=" + compressedLength);
        if (compressedScratch.length < compressedLength) compressedScratch = new byte[compressedLength];
        in.readFully(compressedScratch, 0, compressedLength);
        int expandedLength = w * h * stride;
        if (decodedScratch.length < expandedLength) decodedScratch = new byte[expandedLength];
        if (!zlibInflater.needsInput())
            throw protocolError("Previous zlib rectangle has trailing compressed input");
        zlibInflater.setInput(compressedScratch, 0, compressedLength);
        int length = 0;
        try {
            while (length < expandedLength) {
                int count = zlibInflater.inflate(decodedScratch, length, expandedLength - length);
                if (count == 0) throw protocolError("Truncated or invalid VNC zlib rectangle");
                length += count;
            }
            // Consume the SYNC_FLUSH marker of this persistent compression stream.
            byte[] flush = new byte[32];
            while (!zlibInflater.needsInput()) {
                int before = zlibInflater.getRemaining();
                int count = zlibInflater.inflate(flush);
                if (count != 0) throw protocolError("Extra decompressed zlib pixels");
                if (!zlibInflater.needsInput() && before == zlibInflater.getRemaining())
                    throw protocolError("Invalid zlib stream boundary");
            }
        } catch (DataFormatException error) {
            throw protocolError("Invalid VNC zlib compressed frame", error);
        }
        for (int row = 0; row < h; row++) {
            int at = (y + row) * width + x;
            for (int col = 0, pos = row * w * stride; col < w; col++, pos += stride) {
                pixels[at + col] = decodePixel(decodedScratch, pos);
            }
        }
    }

    /** Returns true when a changed display or size needs a full update. */
    private boolean readFramebufferUpdate(DataInputStream in, long waitNanos, long decodeStart)
            throws IOException {
        in.readUnsignedByte(); // pad
        int count = in.readUnsignedShort();
        int rawRects = 0, zlibRects = 0, copyRects = 0, resizeRects = 0;
        List<FrameRegion> patches = listener.usesFrameRegions() ? new ArrayList<>() : null;
        int[] initialBuffer = pixels;
        int[] lastPixelBuffer = null;
        long rawPixels = 0, nonBlackRawPixels = 0, nonZeroPaddingBytes = 0;
        for (int i = 0; i < count; i++) {
            int x = in.readUnsignedShort(), y = in.readUnsignedShort();
            int w = in.readUnsignedShort(), h = in.readUnsignedShort();
            int encoding = in.readInt();
            if (encoding == -223) { // DesktopSize: x/y must be zero
                if (x != 0 || y != 0) throw protocolError("Invalid DesktopSize");
                if (w != width || h != height) {
                    resize(w, h);
                    resizeRects++;
                }
                continue;
            }
            if (encoding == -308) { // ExtendedDesktopSize; x=reason, y=status
                int screens = in.readUnsignedByte();
                skip(in, 3);
                if (screens > 16 || (screens == 0 && y == 0))
                    throw protocolError("Invalid remote screen count");
                List<RemoteDisplay> screenLayout = new ArrayList<>();
                for (int screen = 0; screen < screens; screen++) {
                    int id = in.readInt();
                    int sx = in.readUnsignedShort(), sy = in.readUnsignedShort();
                    int sw = in.readUnsignedShort(), sh = in.readUnsignedShort();
                    int flags = in.readInt();
                    if (screen == 0) primaryScreenId = id;
                    if (sw > 0 && sh > 0)
                        screenLayout.add(new RemoteDisplay(id & 0xffffffffL,
                                sx, sy, sw, sh, screen == 0 || (flags & 1) != 0));
                }
                publishDisplays(screenLayout, false);
                if (!extendedDesktopSize) {
                    extendedDesktopSize = true;
                    listener.onResizeCapabilityChanged(true);
                }
                listener.onDiagnostic(LogLevel.DEBUG, "ExtendedDesktopSize reply reason=" + x + " status=" + y
                        + " size=" + w + "x" + h + " screens=" + screens);
                if (y == 0 && (w != width || h != height)) {
                    resize(w, h);
                    resizeRects++;
                }
                continue;
            }
            if (appleServer && encoding == 1101) {
                if (readAppleDisplayInfo(in)) resizeRects++;
                continue;
            }
            if (appleServer && encoding == 1105) {
                if (readAppleDisplayInfo2(in, w, h)) resizeRects++;
                continue;
            }
            if (appleServer && encoding == 1100) continue; // Cursor position is in the rectangle header.
            if (appleServer && encoding == 1104) {
                in.readInt(); // Cursor ID. The client already draws its local cursor.
                int length = in.readInt();
                if (length < 0 || length > 4 * 1024 * 1024) throw protocolError("Invalid Apple cursor length");
                skip(in, length);
                continue;
            }
            if (w == 0 || h == 0 || x + w > width || y + h > height)
                throw protocolError("Rectangle outside framebuffer");
            if (encoding == 0) {
                rawRects++;
                rawPixels += (long) w * h;
                int stride = bytesPerPixel();
                byte[] line = new byte[w * stride];
                for (int row = 0; row < h; row++) {
                    in.readFully(line);
                    int at = (y + row) * width + x;
                    for (int col = 0, p = 0; col < w; col++, p += stride) {
                        int color = decodePixel(line, p);
                        if ((color & 0x00ffffff) != 0) nonBlackRawPixels++;
                        if (!fastColor && line[p + 3] != 0) nonZeroPaddingBytes++;
                        pixels[at + col] = color;
                    }
                }
            } else if (encoding == 6) {
                zlibRects++;
                readZlibRegion(in, x, y, w, h);
            } else if (encoding == 1) {
                copyRects++;
                int sourceX = in.readUnsignedShort(), sourceY = in.readUnsignedShort();
                if (sourceX + w > width || sourceY + h > height)
                    throw protocolError("CopyRect source outside framebuffer");
                int[] tmp = new int[w * h];
                for (int row = 0; row < h; row++)
                    System.arraycopy(pixels, (sourceY + row) * width + sourceX, tmp, row * w, w);
                for (int row = 0; row < h; row++)
                    System.arraycopy(tmp, row * w, pixels, (y + row) * width + x, w);
            } else throw protocolError("Unsupported framebuffer encoding " + encoding);
            lastPixelBuffer = pixels;
            if (patches != null) patches.add(snapshotRegion(x, y, w, h));
        }
        boolean hasPixels = lastPixelBuffer != null && lastPixelBuffer == pixels;
        long sequence = hasPixels ? recordPixelFrame() : 0;
        listener.onFrameTiming(TimeUnit.NANOSECONDS.toMillis(waitNanos),
                TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - decodeStart), count);
        framebufferUpdates++;
        if (framebufferUpdates <= 8 || framebufferUpdates % 60 == 0 || resizeRects > 0)
            listener.onDiagnostic(LogLevel.DEBUG, "FramebufferUpdate #" + framebufferUpdates + " rects=" + count
                    + " raw=" + rawRects + " zlib=" + zlibRects
                    + " copy=" + copyRects + " desktopSize=" + resizeRects
                    + " pixelFrame=" + sequence + " rawPixels=" + rawPixels + " nonBlackWire=" + nonBlackRawPixels
                    + " nonZero4thByte=" + nonZeroPaddingBytes + " size=" + width + "x" + height);
        if (hasPixels) {
            // A mid-update DesktopSize invalidates all regions collected for the old buffer.
            if (patches != null && initialBuffer == pixels) listener.onFrameRegions(width, height, patches, pixels);
            else listener.onFrame(width, height, pixels);
        }
        return resizeRects > 0;
    }

    private static BusinessException protocolError(String message) {
        return protocolError(message, null);
    }

    private static BusinessException protocolError(String message, Throwable cause) {
        return new BusinessException(Code.PROTOCOL_ERROR, new IOException(message, cause));
    }

    private static void skip(DataInputStream in, int count) throws IOException {
        byte[] buffer = new byte[8192];
        while (count > 0) {
            int chunk = Math.min(count, buffer.length);
            in.readFully(buffer, 0, chunk);
            count -= chunk;
        }
    }

    /** Legacy VNC DES challenge-response, RFB SecurityType 2; password uses first 8 bytes. */
    public static byte[] encryptChallenge(byte[] challenge, String password) throws Exception {
        if (challenge.length != 16) throw new IllegalArgumentException("Challenge must be 16 bytes");
        byte[] bytes = password.getBytes(StandardCharsets.ISO_8859_1);
        byte[] key = new byte[8];
        for (int i = 0; i < Math.min(8, bytes.length); i++)
            key[i] = (byte) (Integer.reverse(bytes[i] & 0xff) >>> 24);
        Cipher cipher = Cipher.getInstance("DES/ECB/NoPadding");
        cipher.init(Cipher.ENCRYPT_MODE, new SecretKeySpec(key, "DES"));
        return cipher.doFinal(challenge);
    }

    private void write(byte[] data) throws IOException {
        synchronized (writeLock) { output.write(data); output.flush(); }
    }

    @FunctionalInterface private interface OutboundTask {
        void run() throws IOException;
    }

    /** Queue a network write without blocking Android's UI or pointer-input callbacks. */
    private boolean enqueueOutbound(OutboundTask task) {
        if (!active.get() || !ready.get()) return false;
        try {
            outbound.execute(() -> {
                if (!active.get() || !ready.get()) return;
                try {
                    task.run();
                } catch (IOException error) {
                    finish(new BusinessException(Code.CONNECTION_FAILED, error));
                } catch (RuntimeException error) {
                    finish(new BusinessException(Code.INTERNAL_ERROR, error));
                }
            });
            return true;
        } catch (RejectedExecutionException ignored) {
            return false;
        }
    }

    /** Must run on the outbound worker; called only by enqueueOutbound tasks. */
    private void writePointer(int x, int y, int buttons) throws IOException {
        synchronized (writeLock) {
            if (!ready.get() || output == null) return;
            output.writeByte(5);
            output.writeByte(buttons);
            output.writeShort(x);
            output.writeShort(y);
            output.flush();
        }
    }

    public synchronized void sendPointer(int x, int y, int buttons) {
        if (!ready.get()) return;
        pendingMotion = null;
        buttonMask = buttons;
        updateCursor(x, y);
        final int atX = cursorX, atY = cursorY;
        enqueueOutbound(() -> writePointer(atX, atY, buttons));
    }

    @Override public synchronized void setButtons(int buttons) {
        if (buttons != buttonMask) sendPointer(cursorX, cursorY, buttons);
    }

    private void updateCursor(int x, int y) {
        cursorX = clampPointerX(x);
        cursorY = clampPointerY(y);
        listener.onPointerMoved(cursorX, cursorY, width, height);
    }

    @Override public synchronized void sendRelativeMove(float dx, float dy) {
        if (!ready.get()) return;
        float accumulatedX = dx + motionRemainderX, accumulatedY = dy + motionRemainderY;
        int wholeX = Math.round(accumulatedX), wholeY = Math.round(accumulatedY);
        motionRemainderX = accumulatedX - wholeX;
        motionRemainderY = accumulatedY - wholeY;
        if (wholeX != 0 || wholeY != 0) sendAbsoluteMove(cursorX + wholeX, cursorY + wholeY);
    }

    /** Only consecutive motion events share a queue slot. A button, key or wheel seals it. */
    @Override public synchronized void sendAbsoluteMove(int x, int y) {
        if (!ready.get()) return;
        updateCursor(x, y);
        if (pendingMotion == null) {
            Motion motion = new Motion(buttonMask);
            pendingMotion = motion;
            if (!enqueueOutbound(() -> flushMotion(motion))) {
                pendingMotion = null;
                return;
            }
        }
        pendingMotion.x = cursorX;
        pendingMotion.y = cursorY;
    }

    private void flushMotion(Motion motion) throws IOException {
        int x, y;
        synchronized (this) {
            if (pendingMotion == motion) pendingMotion = null;
            x = motion.x;
            y = motion.y;
        }
        writePointer(x, y, motion.buttons);
    }

    public synchronized void click(int button) {
        pendingMotion = null;
        final int atX = cursorX, atY = cursorY, previousButtons = buttonMask;
        enqueueOutbound(() -> {
            writePointer(atX, atY, previousButtons | button);
            writePointer(atX, atY, previousButtons);
        });
    }

    public void scroll(boolean up) { scrollSteps(up, 1); }

    /** Send a wheel burst as one outbound task to keep high-speed scrolling responsive. */
    public synchronized void scrollSteps(boolean up, int count) {
        pendingMotion = null;
        final int steps = Math.max(1, Math.min(8, count));
        final int atX = cursorX, atY = cursorY, previous = buttonMask;
        enqueueOutbound(() -> {
            synchronized (writeLock) {
                if (!ready.get() || output == null) return;
                for (int i = 0; i < steps; i++) {
                    output.writeByte(5); output.writeByte(previous | (up ? 8 : 16));
                    output.writeShort(atX); output.writeShort(atY);
                    output.writeByte(5); output.writeByte(previous);
                    output.writeShort(atX); output.writeShort(atY);
                }
                output.flush();
            }
        });
    }

    public synchronized void sendKey(int keysym, boolean pressed) {
        pendingMotion = null;
        if (!ready.get() || keysym == 0) return;
        if (pressed) keysDown.add(keysym);
        else if (!keysDown.remove(keysym)) return;
        enqueueOutbound(() -> {
            synchronized (writeLock) {
                if (!ready.get() || output == null) return;
                output.writeByte(4);
                output.writeByte(pressed ? 1 : 0);
                output.writeShort(0);
                output.writeInt(keysym);
                output.flush();
            }
        });
    }

    public void releaseAllKeys() {
        for (Integer keysym : new ArrayList<>(keysDown)) sendKey(keysym, false);
    }

    @Override public synchronized void releaseInput() {
        pendingMotion = null;
        setButtons(0);
        releaseAllKeys();
        motionRemainderX = motionRemainderY = 0;
    }

    @Override public synchronized void closeAfterInput() {
        releaseInput();
        if (enqueueOutbound(this::close)) {
            // Bound cleanup if a stalled socket prevents the last key-up from flushing.
            timers.schedule(this::close, 500, TimeUnit.MILLISECONDS);
        } else close();
    }

    @Override public void close() {
        finish(null);
    }

    // Either thread may terminate the transport. The reader publishes the single outcome.
    private synchronized void finish(BusinessException error) {
        if (!closed.compareAndSet(false, true)) return;
        failure = error;
        active.set(false);
        ready.set(false);
        if (frameMonitor != null) frameMonitor.cancel(false);
        outbound.shutdownNow();
        dialer.close();
    }
}
