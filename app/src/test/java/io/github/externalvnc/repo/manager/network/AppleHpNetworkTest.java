package io.github.externalvnc.repo.manager.network;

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
import io.github.externalvnc.common.ConnectionMode;
import java.net.InetAddress;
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

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotEquals;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertThrows;
import static org.robolectric.Shadows.shadowOf;
import static org.robolectric.util.ReflectionHelpers.ClassParameter.from;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 35, application = Application.class, shadows = AppleHpNetworkTest.Dns.class)
public class AppleHpNetworkTest {
    @Test public void directRejectsPublicAnswersAndRequiresCurrentOnLinkPhysicalNetwork() throws Exception {
        var manager = connectivity();
        InetAddress publicAddress = InetAddress.getByName("192.0.2.8");
        InetAddress offLink = InetAddress.getByName("172.29.236.8");
        InetAddress local = InetAddress.getByName("172.29.235.8");
        LinkProperties links = links("wlan0", "172.29.235.2/24", local, 24);
        Dns dns = activate(manager, links, false);
        dns.answers = new InetAddress[] {publicAddress, offLink, local};
        var selected = AppleHpNetwork.resolve(manager, ConnectionMode.DIRECT, "local.invalid");
        assertEquals("local.invalid", dns.host);
        assertEquals(local, selected.address());
        assertNotEquals(0L, selected.requireActiveHandle());
        shadowOf(manager).setActiveNetworkInfo(null);
        assertEquals(Code.APPLE_HP_ROUTE_UNAVAILABLE,
                assertThrows(BusinessException.class, selected::requireActiveHandle).code());
    }

    @Test public void specificGatewayRouteMustNotBeTreatedAsDirectLan() throws Exception {
        var manager = connectivity();
        InetAddress local = InetAddress.getByName("172.29.235.8");
        InetAddress gateway = InetAddress.getByName("172.29.235.1");
        LinkProperties links = links("wlan0", "172.29.235.2/24", local, 24);
        links.addRoute(route("wlan0", local, 32, gateway));
        Dns dns = activate(manager, links, false);
        dns.answers = new InetAddress[]{local};
        assertEquals(Code.APPLE_HP_ROUTE_UNAVAILABLE, assertThrows(BusinessException.class,
                () -> AppleHpNetwork.resolve(manager, ConnectionMode.DIRECT, "local.invalid")).code());
    }

    @Test public void directDoesNotBypassVpnAndTailnetCannotUsePublicSubnetRoute() throws Exception {
        var manager = connectivity();
        InetAddress node = InetAddress.getByName("100.64.0.8");
        InetAddress external = InetAddress.getByName("192.0.2.8");
        LinkProperties links = links("tun0", "100.64.0.2/32", node, 10);
        links.addRoute(route("tun0", external, 24, null));
        Dns dns = activate(manager, links, true);
        dns.answers = new InetAddress[] {external, node};
        assertEquals(Code.APPLE_HP_ROUTE_UNAVAILABLE, assertThrows(BusinessException.class,
                () -> AppleHpNetwork.resolve(manager, ConnectionMode.DIRECT, "local.invalid")).code());
        assertNull(dns.host);
        var selected = AppleHpNetwork.resolve(manager, ConnectionMode.TAILSCALE, "mac.example.ts.net");
        assertEquals(node, selected.address());
        assertNotEquals(0L, selected.requireActiveHandle());

        dns.answers = new InetAddress[]{external};
        assertEquals(Code.APPLE_HP_ROUTE_UNAVAILABLE, assertThrows(BusinessException.class,
                () -> AppleHpNetwork.resolve(manager, ConnectionMode.TAILSCALE, "192.0.2.8")).code());
    }

    @Test public void diagnosticsExcludeDnsNamesAndFailedDnsNeverSwitchesRoute() throws Exception {
        var manager = connectivity();
        InetAddress local = InetAddress.getByName("172.29.235.8");
        Dns dns = activate(manager, links("wlan0", "172.29.235.2/24", local, 24), false);
        assertEquals(Code.APPLE_HP_ROUTE_UNAVAILABLE, assertThrows(BusinessException.class,
                () -> AppleHpNetwork.resolve(manager, ConnectionMode.DIRECT, "mac.tailnet.ts.net")).code());
        assertNull(dns.host);
        var failure = assertThrows(BusinessException.class,
                () -> AppleHpNetwork.resolve(manager, ConnectionMode.DIRECT, "unresolved.invalid"));
        assertEquals(Code.APPLE_HP_DNS_FAILED, failure.code());
        assertNull(failure.getCause());
        assertEquals(failure.code().name(), failure.getMessage());
    }

    private static ConnectivityManager connectivity() {
        return RuntimeEnvironment.getApplication().getSystemService(ConnectivityManager.class);
    }

    private static Dns activate(ConnectivityManager cm, LinkProperties links, boolean vpn) {
        int transport = vpn ? NetworkCapabilities.TRANSPORT_VPN : NetworkCapabilities.TRANSPORT_WIFI;
        int type = vpn ? ConnectivityManager.TYPE_VPN : ConnectivityManager.TYPE_WIFI;
        NetworkInfo info = ShadowNetworkInfo.newInstance(NetworkInfo.DetailedState.CONNECTED, type, 0, true, true);
        var shadow = shadowOf(cm);
        shadow.setActiveNetworkInfo(info);
        Network active = cm.getActiveNetwork();
        NetworkCapabilities caps = new NetworkCapabilities();
        shadowOf(caps).addTransportType(transport);
        shadow.setNetworkCapabilities(active, caps);
        shadow.setLinkProperties(active, links);
        return Shadow.extract(active);
    }

    private static LinkProperties links(String name, String local, InetAddress target, int prefix) {
        LinkProperties links = new LinkProperties();
        links.setInterfaceName(name);
        links.setLinkAddresses(List.of(ReflectionHelpers.callConstructor(LinkAddress.class, from(String.class, local))));
        links.addRoute(route(name, target, prefix, null));
        return links;
    }

    private static RouteInfo route(String name, InetAddress target, int prefix, InetAddress gateway) {
        return ReflectionHelpers.callConstructor(RouteInfo.class,
                from(IpPrefix.class, new IpPrefix(target, prefix)), from(InetAddress.class, gateway),
                from(String.class, name), from(int.class, RouteInfo.RTN_UNICAST));
    }

    @Implements(Network.class)
    public static class Dns extends ShadowNetwork {
        private InetAddress[] answers;
        private String host;

        @Implementation
        public InetAddress[] getAllByName(String hostname) throws UnknownHostException {
            host = hostname;
            if (answers == null) throw new UnknownHostException(hostname);
            return answers.clone();
        }
    }
}
