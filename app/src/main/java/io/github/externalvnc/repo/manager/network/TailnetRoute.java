package io.github.externalvnc.repo.manager.network;

import android.net.ConnectivityManager;
import android.net.LinkAddress;
import android.net.LinkProperties;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.net.RouteInfo;
import android.os.Build;
import io.github.externalvnc.common.BusinessException;
import io.github.externalvnc.common.BusinessException.Code;
import io.github.externalvnc.common.TailnetAddresses;
import java.net.InetAddress;
import java.net.UnknownHostException;
import java.util.ArrayList;
import java.util.List;

/** Owns one connection attempt's Tailnet choice, DNS and specific-subnet policy for every protocol. */
public final class TailnetRoute {
    private final ConnectivityManager connectivity;
    private Network vpn;

    public TailnetRoute(ConnectivityManager connectivity) { this.connectivity = connectivity; }

    public InetAddress[] resolve(String host) { return resolve(host, true); }

    InetAddress[] resolveWithoutDnsDetails(String host) { return resolve(host, false); }

    private InetAddress[] resolve(String host, boolean exposeDnsCause) {
        if (!TailnetAddresses.isSupportedHost(host))
            throw new BusinessException(Code.TAILNET_ADDRESS_INVALID);
        boolean magicDns = TailnetAddresses.isMagicDnsName(host);
        vpn = connectivity.getActiveNetwork();
        requireVpn();
        InetAddress[] answers;
        try {
            answers = vpn.getAllByName(TailnetAddresses.unbracket(host));
        } catch (UnknownHostException error) {
            requireVpn();
            Code code = magicDns ? Code.TAILNET_DNS_FAILED : Code.TAILNET_ADDRESS_INVALID;
            throw new BusinessException(code, exposeDnsCause ? error : null);
        }
        LinkProperties links = requireVpn();
        List<InetAddress> reachable = new ArrayList<>();
        boolean hasSupportedAddress = false;
        for (InetAddress address : answers) {
            if (magicDns ? !TailnetAddresses.isNodeAddress(address) : !isRemoteUnicast(address)) continue;
            hasSupportedAddress = true;
            if (hasRoute(links, address)) reachable.add(address);
        }
        if (!hasSupportedAddress) throw new BusinessException(Code.TAILNET_ADDRESS_INVALID);
        if (reachable.isEmpty()) throw new BusinessException(Code.TAILNET_ROUTE_UNAVAILABLE);
        return reachable.toArray(new InetAddress[0]);
    }

    public Network networkFor(InetAddress address) {
        if (!hasRoute(requireVpn(), address)) throw new BusinessException(Code.TAILNET_ROUTE_UNAVAILABLE);
        return vpn;
    }

    private LinkProperties requireVpn() {
        if (vpn == null || !vpn.equals(connectivity.getActiveNetwork()))
            throw new BusinessException(Code.TAILNET_VPN_UNAVAILABLE);
        NetworkCapabilities capabilities = connectivity.getNetworkCapabilities(vpn);
        LinkProperties links = connectivity.getLinkProperties(vpn);
        if (capabilities != null && capabilities.hasTransport(NetworkCapabilities.TRANSPORT_VPN) && links != null) {
            for (LinkAddress local : links.getLinkAddresses()) {
                if (TailnetAddresses.isNodeAddress(local.getAddress())) return links;
            }
        }
        throw new BusinessException(Code.TAILNET_VPN_UNAVAILABLE);
    }

    private static boolean isRemoteUnicast(InetAddress address) {
        return !address.isAnyLocalAddress() && !address.isLoopbackAddress()
                && !address.isLinkLocalAddress() && !address.isMulticastAddress();
    }

    private static boolean hasRoute(LinkProperties links, InetAddress address) {
        RouteInfo best = null;
        for (RouteInfo route : links.getRoutes()) {
            if (route.matches(address) && (best == null
                    || route.getDestination().getPrefixLength() > best.getDestination().getPrefixLength())) {
                best = route;
            }
        }
        // Subnet destinations must match a specific VPN route. A default route can be an exit node.
        return best != null && (TailnetAddresses.isNodeAddress(address) || !best.isDefaultRoute())
                && (Build.VERSION.SDK_INT < 33 || best.getType() == RouteInfo.RTN_UNICAST);
    }
}
