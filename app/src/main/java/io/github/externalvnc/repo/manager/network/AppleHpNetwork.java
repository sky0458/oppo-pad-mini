package io.github.externalvnc.repo.manager.network;

import android.net.ConnectivityManager;
import android.net.LinkProperties;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.net.RouteInfo;
import android.os.Build;
import io.github.externalvnc.common.BusinessException;
import io.github.externalvnc.common.BusinessException.Code;
import io.github.externalvnc.common.ConnectionMode;
import io.github.externalvnc.common.TailnetAddresses;
import java.net.InetAddress;
import java.net.UnknownHostException;
import java.util.Objects;

/** An Apple HP attempt can only own one scoped endpoint and one Android network. */
public final class AppleHpNetwork {
    private final ConnectivityManager connectivity;
    private final ConnectionMode mode;
    private final Network network;
    private final InetAddress address;
    private final TailnetRoute tailnet;

    private AppleHpNetwork(ConnectivityManager connectivity, ConnectionMode mode, Network network,
                           InetAddress address, TailnetRoute tailnet) {
        this.connectivity = connectivity;
        this.mode = mode;
        this.network = network;
        this.address = address;
        this.tailnet = tailnet;
    }

    /** Resolves only on the selected Android Network; does not open or scan any socket. */
    public static AppleHpNetwork resolve(ConnectivityManager connectivity, ConnectionMode mode, String host) {
        Objects.requireNonNull(mode);
        Objects.requireNonNull(host);
        if (mode == ConnectionMode.TAILSCALE) return resolveTailnet(connectivity, host);
        if (TailnetAddresses.isMagicDnsName(host)) throw new BusinessException(Code.APPLE_HP_ROUTE_UNAVAILABLE);
        Network active = connectivity.getActiveNetwork();
        LinkProperties links = requireLan(connectivity, active);
        InetAddress[] addresses = lanAddresses(active, TailnetAddresses.unbracket(host));
        for (InetAddress candidate : addresses) {
            if (allowedAddress(mode, candidate) && onLink(links, candidate)) {
                var pinned = new AppleHpNetwork(connectivity, mode, active, candidate, null);
                pinned.requireActiveHandle();
                return pinned;
            }
        }
        throw new BusinessException(Code.APPLE_HP_ROUTE_UNAVAILABLE);
    }

    private static AppleHpNetwork resolveTailnet(ConnectivityManager connectivity, String host) {
        var route = new TailnetRoute(connectivity);
        for (InetAddress candidate : tailnetAddresses(route, host)) {
            if (!allowedAddress(ConnectionMode.TAILSCALE, candidate)) continue;
            Network active = route.networkFor(candidate);
            var pinned = new AppleHpNetwork(connectivity, ConnectionMode.TAILSCALE, active, candidate, route);
            pinned.requireActiveHandle();
            return pinned;
        }
        throw new BusinessException(Code.APPLE_HP_ROUTE_UNAVAILABLE);
    }

    private static InetAddress[] tailnetAddresses(TailnetRoute tailnet, String host) {
        try {
            return tailnet.resolve(host);
        } catch (BusinessException failure) {
            // Do not propagate DNS exception messages from the legacy VNC route.
            throw new BusinessException(failure.code());
        }
    }

    private static InetAddress[] lanAddresses(Network network, String host) {
        try {
            return network.getAllByName(host);
        } catch (UnknownHostException failure) {
            // The Android exception can include the user's configured hostname.
            throw new BusinessException(Code.APPLE_HP_DNS_FAILED);
        }
    }

    private static LinkProperties requireLan(ConnectivityManager cm, Network active) {
        if (active == null || !active.equals(cm.getActiveNetwork()))
            throw new BusinessException(Code.APPLE_HP_ROUTE_UNAVAILABLE);
        NetworkCapabilities caps = cm.getNetworkCapabilities(active);
        if (caps == null || caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)
                || !(caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)
                     || caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)))
            throw new BusinessException(Code.APPLE_HP_ROUTE_UNAVAILABLE);
        LinkProperties links = cm.getLinkProperties(active);
        if (links == null) throw new BusinessException(Code.APPLE_HP_ROUTE_UNAVAILABLE);
        return links;
    }

    private static boolean onLink(LinkProperties links, InetAddress target) {
        RouteInfo best = null;
        for (RouteInfo candidate : links.getRoutes()) {
            if (candidate.matches(target) && (best == null
                    || candidate.getDestination().getPrefixLength() > best.getDestination().getPrefixLength())) {
                best = candidate;
            }
        }
        return best != null && !best.isDefaultRoute() && !best.hasGateway()
                && (Build.VERSION.SDK_INT < 33 || best.getType() == RouteInfo.RTN_UNICAST);
    }

    static boolean allowedAddress(ConnectionMode mode, InetAddress address) {
        if (TailnetAddresses.isNodeAddress(address)) return mode == ConnectionMode.TAILSCALE;
        byte[] raw = address.getAddress();
        if (raw.length == 16) return (raw[0] & 0xfe) == 0xfc;
        if (raw.length != 4) return false;
        int a = raw[0] & 0xff, b = raw[1] & 0xff;
        return a == 10 || (a == 172 && b >= 16 && b <= 31) || (a == 192 && b == 168);
    }

    public InetAddress address() { return address; }

    /**
     * The native owner must bind every TCP/UDP descriptor to this handle before connect and
     * stop the attempt after a change. A handle alone isn't evidence of native socket binding.
     */
    public long requireActiveHandle() {
        if (mode == ConnectionMode.TAILSCALE) {
            if (tailnet == null || !network.equals(tailnet.networkFor(address)))
                throw new BusinessException(Code.APPLE_HP_ROUTE_UNAVAILABLE);
        } else if (!onLink(requireLan(connectivity, network), address)) {
            throw new BusinessException(Code.APPLE_HP_ROUTE_UNAVAILABLE);
        }
        long handle = network.getNetworkHandle();
        if (handle == 0) throw new BusinessException(Code.APPLE_HP_ROUTE_UNAVAILABLE);
        return handle;
    }
}
