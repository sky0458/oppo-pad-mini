package io.github.externalvnc.repo.manager.rfb;

import android.net.ConnectivityManager;
import io.github.externalvnc.repo.manager.network.TailnetRoute;

import java.io.IOException;
import java.net.InetAddress;
import java.net.Socket;

/** Pins DNS and all candidate sockets to the caller's active Tailnet VPN for this attempt. */
final class TailnetNetwork implements TcpDialer.NetworkAccess {
    private final TailnetRoute route;

    TailnetNetwork(ConnectivityManager connectivity) {
        route = new TailnetRoute(connectivity);
    }

    @Override public InetAddress[] resolve(String host) {
        return route.resolve(host);
    }

    @Override public Socket openSocket(InetAddress address) throws IOException {
        return route.networkFor(address).getSocketFactory().createSocket();
    }
}
