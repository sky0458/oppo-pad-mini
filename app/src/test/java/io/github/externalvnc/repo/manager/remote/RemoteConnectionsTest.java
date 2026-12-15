package io.github.externalvnc.repo.manager.remote;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertThrows;

import io.github.externalvnc.common.AuthMode;
import io.github.externalvnc.common.BusinessException;
import io.github.externalvnc.common.BusinessException.Code;
import io.github.externalvnc.common.ConnectionMode;
import io.github.externalvnc.common.ConnectionProfile;
import io.github.externalvnc.common.RemoteProtocol;
import io.github.externalvnc.repo.RemoteConnection;
import java.util.ArrayList;
import java.util.List;
import org.junit.Test;

public class RemoteConnectionsTest {
    @Test public void selectedProtocolOwnsCredentialsAndErrorsWithoutImplicitFallback() {
        var visited = new ArrayList<RemoteProtocol>();
        var authFailed = BusinessException.authRejected(AuthMode.AUTO);
        var routes = new RemoteConnections(record(visited, RemoteProtocol.VNC), record(visited, RemoteProtocol.RDP),
                (profile, user, password, mode, sink) -> {
                    visited.add(profile.protocol);
                    throw authFailed;
                });
        connect(routes, RemoteProtocol.VNC, ConnectionMode.DIRECT);
        connect(routes, RemoteProtocol.RDP, ConnectionMode.DIRECT);
        assertSame(authFailed, assertThrows(BusinessException.class,
                () -> connect(routes, RemoteProtocol.APPLE_HP, ConnectionMode.TAILSCALE)));
        assertEquals(List.of(RemoteProtocol.VNC, RemoteProtocol.RDP, RemoteProtocol.APPLE_HP), visited);
    }

    @Test public void unavailableHpNeverTouchesAnEnabledBackend() {
        var visited = new ArrayList<RemoteProtocol>();
        var routes = new RemoteConnections(record(visited, RemoteProtocol.VNC), record(visited, RemoteProtocol.RDP), null);
        assertEquals(Code.APPLE_HP_UNAVAILABLE, assertThrows(BusinessException.class,
                () -> connect(routes, RemoteProtocol.APPLE_HP, ConnectionMode.DIRECT)).code());
        assertEquals(List.of(), visited);
    }

    private static void connect(RemoteConnections routes, RemoteProtocol protocol, ConnectionMode network) {
        var profile = new ConnectionProfile("fixture-id", "Fixture", "fixture.example",
                protocol == RemoteProtocol.RDP ? 3389 : 5900, "local-user", AuthMode.AUTO,
                network, 1L, 0L, protocol, "");
        routes.create(profile, profile.username, "test-password", profile.authMode, null);
    }

    private static RemoteConnection.Factory record(List<RemoteProtocol> visited, RemoteProtocol expected) {
        return (profile, user, password, mode, sink) -> {
            assertEquals(expected, profile.protocol);
            visited.add(expected);
            return null;
        };
    }
}
