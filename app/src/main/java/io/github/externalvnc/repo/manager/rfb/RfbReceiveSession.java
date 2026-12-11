package io.github.externalvnc.repo.manager.rfb;

import io.github.externalvnc.common.DesktopEvents;
import io.github.externalvnc.common.LogLevel;
import io.github.externalvnc.repo.manager.rfb.codec.WireInput;
import java.io.DataInputStream;
import java.io.IOException;
import java.net.Socket;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;

/** One transport receive lifetime. Only the reader selects or retires its backend;
 * watchdog observes scalar progress and short-lived TCP diagnostics. */
final class RfbReceiveSession {
    private final SocketProgress progress;
    private final TcpDialer dialer;
    private final DesktopEvents listener;
    private final BooleanSupplier active;
    private volatile WireInput receive;
    private volatile Socket receiveSocket;
    private volatile BoundedReceiveInput prefetch;
    private TcpDialer.DirectReceive nativeReceive;
    private long lastReceiveReport;

    RfbReceiveSession(SocketProgress progress, TcpDialer dialer, DesktopEvents listener,
                      BooleanSupplier active) {
        this.progress = progress;
        this.dialer = dialer;
        this.listener = listener;
        this.active = active;
    }

    Socket connect(String host, int port) throws IOException {
        // A Java-only sink cannot consume direct payloads. Keep its established
        // byte-array socket path instead of paying the channel adapter overhead.
        boolean direct = listener.usesNativeFrameDelivery()
                && !"JAVA_REFERENCE".equals(System.getProperty("externalvnc.pixelBackend", "AUTO"));
        return dialer.connect(host, port, direct);
    }

    WireInput open(Socket connection) throws IOException {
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

    void activate(WireInput input, Socket connection) {
        if (prefetch != null) prefetch.start();
        else if ("NATIVE".equals(System.getProperty("externalvnc.receive", "NIO"))) {
            nativeReceive = dialer.nativeReceive(connection, active);
            if (nativeReceive != null) {
                var reader = nativeReceive;
                input.activateDirect(target -> progress.readDirect(reader, target));
            } else input.activateDirect();
        } else input.activateDirect();
        listener.onDiagnostic(LogLevel.DEBUG, "NETWORK_RECEIVE",
                input.receiveSummary() + " native=" + (nativeReceive != null) + " prefetch=" + (prefetch != null));
    }

    void retire() {
        var ring = prefetch;
        if (ring != null) {
            ring.close();
            if (!ring.awaitStopped())
                listener.onDiagnostic(LogLevel.WARN, "NETWORK_RECEIVE", "Receive producer drain exceeded 1000ms");
        }
        closeNativeReceive();
        receiveSocket = null;
    }

    private void closeNativeReceive() {
        var reader = nativeReceive;
        nativeReceive = null;
        if (reader == null) return;
        try { reader.close(); }
        catch (IOException failure) {
            // A duplicate must never be retried after close: its FD may be reused.
            listener.onDiagnostic(LogLevel.WARN, "NETWORK_RECEIVE",
                    "Native receive close failed type=" + failure.getClass().getSimpleName());
        }
    }

    long readerWaitingSince() {
        var ring = prefetch;
        return ring == null ? progress.readingSince : ring.waitingSince();
    }

    void report(long now) {
        if (receive == null || now - lastReceiveReport < TimeUnit.SECONDS.toNanos(30)) return;
        lastReceiveReport = now;
        var ring = prefetch;
        listener.onDiagnostic(LogLevel.DEBUG, "NETWORK_RECEIVE",
                receive.receiveSummary() + (ring == null ? "" : ring.summary())
                        + " " + dialer.socketDiagnostics(receiveSocket));
    }


    long responseLatency(long measured) { return prefetch == null ? measured : -1; }

    static void skipColorMap(DataInputStream in) throws IOException {
        in.readUnsignedByte();
        in.readUnsignedShort();
        AppleDisplayProtocol.skip(in, in.readUnsignedShort() * 6);
    }

    static void skipClipboard(DataInputStream in) throws IOException {
        AppleDisplayProtocol.skip(in, 3);
        int len = in.readInt();
        if (len < 0 || len > 1048576) throw AppleDisplayProtocol.protocolError("Invalid clipboard length", null);
        AppleDisplayProtocol.skip(in, len);
    }
}
