package io.github.externalvnc.repo.manager.rfb;

import android.net.ConnectivityManager;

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
        return new RfbClient(profile.host, profile.port, username, password, mode, events, new TcpDialer(network),
                io.github.externalvnc.common.TrafficExperiment::available, resolutionDiagnostic, pixelHandoff);
    }
}
