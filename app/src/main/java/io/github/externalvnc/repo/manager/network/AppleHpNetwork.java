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
import java.util.function.LongSupplier;

/** An Apple HP attempt can only own one scoped endpoint and one Android network. */
public final class AppleHpNetwork {
    private final InetAddress address;
    private final LongSupplier handle;

    private AppleHpNetwork(InetAddress address, LongSupplier handle) {
        this.address = address;
        this.handle = handle;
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
        if (addresses.length == 0) throw new BusinessException(Code.APPLE_HP_DNS_FAILED);
        for (InetAddress candidate : addresses) {
            if (allowedAddress(mode, candidate) && onLink(links, candidate))
                return checked(candidate, () -> lanHandle(connectivity, active, candidate));
        }
        throw new BusinessException(Code.APPLE_HP_ROUTE_UNAVAILABLE);
    }

    private static AppleHpNetwork resolveTailnet(ConnectivityManager connectivity, String host) {
        var route = new TailnetRoute(connectivity);
        for (InetAddress candidate : route.resolveWithoutDnsDetails(host)) {
            if (allowedAddress(ConnectionMode.TAILSCALE, candidate))
                return checked(candidate, () -> route.networkHandleFor(candidate));
        }
        throw new BusinessException(Code.APPLE_HP_ROUTE_UNAVAILABLE);
    }

    private static AppleHpNetwork checked(InetAddress address, LongSupplier handle) {
        var pinned = new AppleHpNetwork(address, handle);
        pinned.requireActiveHandle();
        return pinned;
    }

    private static InetAddress[] lanAddresses(Network network, String host) {
        try {
            return network.getAllByName(host);
        } catch (UnknownHostException failure) {
            // The Android exception can include the user's configured hostname.
            return new InetAddress[0];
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

    private static long lanHandle(ConnectivityManager manager, Network network, InetAddress address) {
        if (!onLink(requireLan(manager, network), address))
            throw new BusinessException(Code.APPLE_HP_ROUTE_UNAVAILABLE);
        return network.getNetworkHandle();
    }

    private static boolean onLink(LinkProperties links, InetAddress target) {
        RouteInfo best = null;
        for (RouteInfo candidate : links.getRoutes()) {
            if (candidate.matches(target) && (best == null
                    || candidate.getDestination().getPrefixLength() > best.getDestination().getPrefixLength())) {
                best = candidate;
            }
        }
        if (best == null || best.isDefaultRoute()
                || (Build.VERSION.SDK_INT >= 33 && best.getType() != RouteInfo.RTN_UNICAST)) return false;
        InetAddress gateway = best.getGateway();
        return gateway == null || gateway.isAnyLocalAddress();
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
        long active = handle.getAsLong();
        if (active == 0) throw new BusinessException(Code.APPLE_HP_ROUTE_UNAVAILABLE);
        return active;
    }
}
