package io.github.externalvnc.repo.manager.rfb;

import android.app.Application;
import android.net.ConnectivityManager;
import android.net.IpPrefix;
import android.net.LinkAddress;
import android.net.LinkProperties;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.net.NetworkInfo;
import android.net.RouteInfo;

import io.github.externalvnc.common.BusinessException;
import io.github.externalvnc.common.BusinessException.Code;

import java.net.InetAddress;
import java.net.Socket;
import java.net.UnknownHostException;
import java.util.List;

import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;
import org.robolectric.annotation.Implementation;
import org.robolectric.annotation.Implements;
import org.robolectric.shadow.api.Shadow;
import org.robolectric.shadows.ShadowNetwork;
import org.robolectric.shadows.ShadowNetworkInfo;
import org.robolectric.util.ReflectionHelpers;

import static org.junit.Assert.*;
import static org.robolectric.Shadows.shadowOf;
import static org.robolectric.util.ReflectionHelpers.ClassParameter.from;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 35, application = Application.class, shadows = TailnetNetworkTest.VpnDns.class)
public class TailnetNetworkTest {
    private static final String HOST = "studio.example.ts.net";

    @Test public void pinsDnsAndSocketToSameVpnAndFiltersPublicAnswers() throws Exception {
        ConnectivityManager connectivity = connectivity();
        LinkProperties links = linkProperties("100.64.0.2/32");
        InetAddress tailnet = InetAddress.getByName("100.64.0.8");
        InetAddress other = InetAddress.getByName("192.0.2.8");
        links.addRoute(route(tailnet, 10, RouteInfo.RTN_UNICAST));
        links.addRoute(route(other, 24, RouteInfo.RTN_UNICAST));
        VpnDns vpn = activateVpn(connectivity, links);
        vpn.answers = new InetAddress[]{other, tailnet};

        TailnetNetwork attempt = new TailnetNetwork(connectivity);
        assertArrayEquals(new InetAddress[]{tailnet}, attempt.resolve(HOST));
        assertEquals(HOST, vpn.host);
        try (Socket socket = attempt.openSocket(tailnet)) {
            assertTrue(vpn.isSocketBound(socket));
        }

        shadowOf(connectivity).setActiveNetworkInfo(null);
        assertEquals(Code.TAILNET_VPN_UNAVAILABLE,
                assertThrows(BusinessException.class, () -> attempt.openSocket(tailnet)).code());
    }

    @Test public void pinsIpv4AndIpv6SubnetHostsToVpnWithMatchingRoutes() throws Exception {
        ConnectivityManager connectivity = connectivity();
        LinkProperties links = linkProperties("100.64.0.2/32");
        InetAddress ipv4 = InetAddress.getByName("192.168.50.25");
        InetAddress ipv6 = InetAddress.getByName("fd12:3456:789a::25");
        links.addRoute(route(ipv4, 24, RouteInfo.RTN_UNICAST));
        links.addRoute(route(ipv6, 64, RouteInfo.RTN_UNICAST));
        VpnDns vpn = activateVpn(connectivity, links);

        for (InetAddress host : List.of(ipv4, ipv6)) {
            TailnetNetwork attempt = new TailnetNetwork(connectivity);
            vpn.answers = new InetAddress[]{host};
            assertArrayEquals(new InetAddress[]{host}, attempt.resolve(host.getHostAddress()));
            try (Socket socket = attempt.openSocket(host)) {
                assertTrue(vpn.isSocketBound(socket));
            }
        }
    }

    @Test public void subnetRequiresSpecificRouteAndRechecksItBeforeDialing() throws Exception {
        ConnectivityManager connectivity = connectivity();
        LinkProperties links = linkProperties("100.64.0.2/32");
        InetAddress subnet = InetAddress.getByName("192.168.50.25");
        links.addRoute(route(subnet, 0, RouteInfo.RTN_UNICAST));
        VpnDns vpn = activateVpn(connectivity, links);
        vpn.answers = new InetAddress[]{subnet};
        TailnetNetwork attempt = new TailnetNetwork(connectivity);
        assertEquals(Code.TAILNET_ROUTE_UNAVAILABLE,
                assertThrows(BusinessException.class, () -> attempt.resolve(subnet.getHostAddress())).code());

        links.addRoute(route(subnet, 24, RouteInfo.RTN_UNICAST));
        assertArrayEquals(new InetAddress[]{subnet}, attempt.resolve(subnet.getHostAddress()));
        links.addRoute(route(subnet, 32, RouteInfo.RTN_THROW));
        assertEquals(Code.TAILNET_ROUTE_UNAVAILABLE,
                assertThrows(BusinessException.class, () -> attempt.openSocket(subnet)).code());
        assertEquals(0, vpn.boundSocketCount());
    }

    @Test public void distinguishesMissingTailnetVpnDnsAddressAndRoute() throws Exception {
        ConnectivityManager connectivity = connectivity();
        TailnetNetwork attempt = new TailnetNetwork(connectivity);
        assertEquals(Code.TAILNET_VPN_UNAVAILABLE,
                assertThrows(BusinessException.class, () -> attempt.resolve(HOST)).code());

        LinkProperties links = linkProperties("100.64.0.2/32");
        InetAddress tailnet = InetAddress.getByName("100.64.0.8");
        links.addRoute(route(tailnet, 10, RouteInfo.RTN_UNICAST));
        links.addRoute(route(tailnet, 32, RouteInfo.RTN_THROW));
        VpnDns vpn = activateVpn(connectivity, links);
        assertEquals(Code.TAILNET_DNS_FAILED,
                assertThrows(BusinessException.class, () -> attempt.resolve(HOST)).code());
        vpn.answers = new InetAddress[]{InetAddress.getByName("192.0.2.8")};
        assertEquals(Code.TAILNET_ADDRESS_INVALID,
                assertThrows(BusinessException.class, () -> attempt.resolve(HOST)).code());
        vpn.answers = new InetAddress[]{tailnet};
        assertEquals(Code.TAILNET_ROUTE_UNAVAILABLE,
                assertThrows(BusinessException.class, () -> attempt.resolve(HOST)).code());
    }

    @Test public void resolvesBracketedTailnetIpv6OnVpn() throws Exception {
        ConnectivityManager connectivity = connectivity();
        InetAddress tailnet = InetAddress.getByName("fd7a:115c:a1e0::8");
        LinkProperties links = linkProperties("fd7a:115c:a1e0::2/128");
        links.addRoute(route(tailnet, 48, RouteInfo.RTN_UNICAST));
        VpnDns vpn = activateVpn(connectivity, links);
        vpn.answers = new InetAddress[]{tailnet};

        assertArrayEquals(new InetAddress[]{tailnet},
                new TailnetNetwork(connectivity).resolve("[fd7a:115c:a1e0::8]"));
        assertEquals("fd7a:115c:a1e0::8", vpn.host);
    }

    private static ConnectivityManager connectivity() {
        return RuntimeEnvironment.getApplication().getSystemService(ConnectivityManager.class);
    }

    private static VpnDns activateVpn(ConnectivityManager connectivity, LinkProperties links) {
        var shadow = shadowOf(connectivity);
        NetworkInfo info = ShadowNetworkInfo.newInstance(NetworkInfo.DetailedState.CONNECTED,
                ConnectivityManager.TYPE_VPN, 0, true, true);
        shadow.setActiveNetworkInfo(info);
        Network network = connectivity.getActiveNetwork();
        NetworkCapabilities caps = new NetworkCapabilities();
        shadowOf(caps).addTransportType(NetworkCapabilities.TRANSPORT_VPN);
        shadow.setNetworkCapabilities(network, caps);
        shadow.setLinkProperties(network, links);
        return Shadow.extract(network);
    }

    private static LinkProperties linkProperties(String local) {
        LinkProperties links = new LinkProperties();
        links.setInterfaceName("tun0");
        links.setLinkAddresses(List.of(ReflectionHelpers.callConstructor(LinkAddress.class, from(String.class, local))));
        return links;
    }

    private static RouteInfo route(InetAddress address, int length, int type) {
        return ReflectionHelpers.callConstructor(RouteInfo.class,
                from(IpPrefix.class, new IpPrefix(address, length)), from(InetAddress.class, null),
                from(String.class, "tun0"), from(int.class, type));
    }

    @Implements(Network.class)
    public static class VpnDns extends ShadowNetwork {
        InetAddress[] answers;
        String host;

        @Implementation
        public InetAddress[] getAllByName(String hostname) throws UnknownHostException {
            host = hostname;
            if (answers == null) throw new UnknownHostException();
            return answers;
        }
    }
}
