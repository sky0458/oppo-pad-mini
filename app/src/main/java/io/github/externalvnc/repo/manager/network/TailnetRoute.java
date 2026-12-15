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
import java.io.IOException;
import java.net.InetAddress;
import java.net.Socket;
import java.net.UnknownHostException;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Function;
import java.util.function.Supplier;

/** Owns one connection attempt's Tailnet choice, DNS and specific-subnet policy for every protocol. */
public final class TailnetRoute {
    private final Supplier<Network> activeNetwork;
    private final Function<Network, LinkProperties> networkLinks;
    private final Function<Network, NetworkCapabilities> networkCapabilities;
    private Network vpn;

    public TailnetRoute(ConnectivityManager connectivity) {
        activeNetwork = connectivity::getActiveNetwork;
        networkLinks = connectivity::getLinkProperties;
        networkCapabilities = connectivity::getNetworkCapabilities;
    }

    public InetAddress[] resolve(String host) { return resolve(host, true); }

    InetAddress[] resolveWithoutDnsDetails(String host) { return resolve(host, false); }

    private InetAddress[] resolve(String host, boolean exposeDnsCause) {
        if (!TailnetAddresses.isSupportedHost(host))
            throw new BusinessException(Code.TAILNET_ADDRESS_INVALID);
        boolean magicDns = TailnetAddresses.isMagicDnsName(host);
        Network selected = activeNetwork.get();
        vpn = selected;
        requireVpn(selected);
        InetAddress[] answers;
        UnknownHostException dnsFailure = null;
        try {
            answers = selected.getAllByName(TailnetAddresses.unbracket(host));
        } catch (UnknownHostException error) {
            answers = new InetAddress[0];
            dnsFailure = error;
        }
        LinkProperties links = requireVpn(selected);
        if (dnsFailure != null) {
            Code code = magicDns ? Code.TAILNET_DNS_FAILED : Code.TAILNET_ADDRESS_INVALID;
            throw new BusinessException(code, exposeDnsCause ? dnsFailure : null);
        }
        return reachable(magicDns, links, answers);
    }

    private static InetAddress[] reachable(boolean magicDns, LinkProperties links, InetAddress[] answers) {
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

    public Socket openSocket(InetAddress address) throws IOException {
        return checkedNetwork(address).getSocketFactory().createSocket();
    }

    long networkHandleFor(InetAddress address) {
        return checkedNetwork(address).getNetworkHandle();
    }

    private Network checkedNetwork(InetAddress address) {
        Network active = activeNetwork.get();
        if (!hasRoute(requireVpn(active), address)) throw new BusinessException(Code.TAILNET_ROUTE_UNAVAILABLE);
        return active;
    }

    private LinkProperties requireVpn(Network sample) {
        if (sample == null || !sample.equals(vpn) || !sample.equals(activeNetwork.get()))
            throw new BusinessException(Code.TAILNET_VPN_UNAVAILABLE);
        NetworkCapabilities capabilities = networkCapabilities.apply(sample);
        LinkProperties links = networkLinks.apply(sample);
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
