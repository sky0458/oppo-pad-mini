package io.github.externalvnc.repo.manager.rfb;

import android.net.ConnectivityManager;
import android.os.Build;
import android.os.ParcelFileDescriptor;
import io.github.externalvnc.repo.manager.rfb.codec.NativeSocketIo;
import java.io.IOException;
import java.net.Socket;
import java.nio.ByteBuffer;
import java.util.function.BooleanSupplier;

import io.github.externalvnc.common.AuthMode;
import io.github.externalvnc.common.ConnectionMode;
import io.github.externalvnc.common.ConnectionProfile;
import io.github.externalvnc.common.DesktopEvents;
import io.github.externalvnc.repo.RemoteConnection;

public final class RfbConnections implements RemoteConnection.Factory {
    private final ConnectivityManager connectivity;
    private final boolean resolutionDiagnostic;
    private final PixelResourceHandoff pixelHandoff = new PixelResourceHandoff();

    public RfbConnections(ConnectivityManager connectivity, boolean resolutionDiagnostic) {
        this.connectivity = connectivity;
        this.resolutionDiagnostic = resolutionDiagnostic;
    }

    @Override public RemoteConnection create(ConnectionProfile profile, String username, String password,
                                             AuthMode mode, DesktopEvents events) {
        TailnetNetwork network = profile.connectionMode == ConnectionMode.TAILSCALE
                ? new TailnetNetwork(connectivity) : null;
        return new RfbClient(profile.host, profile.port, username, password, mode, events, new TcpDialer(network, new AndroidSocketAccess()),
                io.github.externalvnc.common.TrafficExperiment::available, resolutionDiagnostic, pixelHandoff);
    }
    /** fromSocket is a real dup only on API29+. Never read from an
     * unbound replacement socket or close a borrowed descriptor. */
    private static final class AndroidSocketAccess implements TcpDialer.SocketAccess {
        @Override public TcpDialer.DirectReceive open(Socket socket, BooleanSupplier active) {
            if (Build.VERSION.SDK_INT < 29 || !NativeSocketIo.available()) return null;
            try {
                var descriptor = ParcelFileDescriptor.fromSocket(socket);
                if (descriptor == null) return null;
                return new AndroidReceive(descriptor, active);
            } catch (RuntimeException unavailable) { return null; }
        }

        @Override public String diagnostics(Socket socket) {
            if (Build.VERSION.SDK_INT < 29 || !NativeSocketIo.available()) return "tcpInfo=unavailable";
            try (var descriptor = ParcelFileDescriptor.fromSocket(socket)) {
                if (descriptor == null) return "tcpInfo=unavailable";
                return NativeSocketIo.diagnostics(descriptor.getFd());
            } catch (IOException | RuntimeException unavailable) { return "tcpInfo=unavailable"; }
        }
    }

    private static final class AndroidReceive implements TcpDialer.DirectReceive {
        private final ParcelFileDescriptor descriptor;
        private final BooleanSupplier active;
        AndroidReceive(ParcelFileDescriptor descriptor, BooleanSupplier active) {
            this.descriptor = descriptor;
            this.active = active;
        }

        @Override public int read(ByteBuffer target) throws IOException {
            while (active.getAsBoolean()) {
                int count = NativeSocketIo.read(descriptor.getFd(), target);
                if (count != 0) return count;
            }
            throw new IOException("Native receive cancelled");
        }

        @Override public void close() {
            try { descriptor.close(); }
            catch (IOException ignored) { }
        }
    }
}
