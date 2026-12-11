package io.github.externalvnc.repo.manager.rfb;

import android.net.ConnectivityManager;
import android.os.Build;
import android.os.ParcelFileDescriptor;
import io.github.externalvnc.repo.manager.rfb.codec.NativeSocketIo;
import java.io.IOException;
import java.net.Socket;
import java.util.function.BooleanSupplier;

import io.github.externalvnc.common.AuthMode;
import io.github.externalvnc.common.ConnectionMode;
import io.github.externalvnc.common.ConnectionProfile;
import io.github.externalvnc.common.DesktopEvents;
import io.github.externalvnc.repo.RemoteConnection;

public final class RfbConnections implements RemoteConnection.Factory, TcpDialer.SocketAccess {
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
        return new RfbClient(profile.host, profile.port, username, password, mode, events, new TcpDialer(network, this),
                io.github.externalvnc.common.TrafficExperiment::available, resolutionDiagnostic, pixelHandoff);
    }
    /** The existing connectivity adapter alone accesses Android descriptors.
     * The reader borrows a true duplicate on API29+ and never replaces VPN routing. */
    @Override public TcpDialer.DirectReceive open(Socket socket, BooleanSupplier active) {
        if (Build.VERSION.SDK_INT < 29 || !NativeSocketIo.available()) return null;
        ParcelFileDescriptor descriptor;
        try { descriptor = ParcelFileDescriptor.fromSocket(socket); }
        catch (RuntimeException unavailable) { return null; }
        if (descriptor == null) return null;
        return new PollingReceive(target -> NativeSocketIo.read(descriptor.getFd(), target),
                active, descriptor::close);
    }

    @Override public String diagnostics(Socket socket) {
        if (Build.VERSION.SDK_INT < 29 || !NativeSocketIo.available()) return "tcpInfo=unavailable";
        try (var descriptor = ParcelFileDescriptor.fromSocket(socket)) {
            if (descriptor == null) return "tcpInfo=unavailable";
            return NativeSocketIo.diagnostics(descriptor.getFd());
        } catch (IOException | RuntimeException unavailable) { return "tcpInfo=unavailable"; }
    }
}
