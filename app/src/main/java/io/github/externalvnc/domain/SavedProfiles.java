package io.github.externalvnc.domain;

import java.util.List;
import java.util.UUID;
import io.github.externalvnc.common.AuthMode;
import io.github.externalvnc.common.BusinessException;
import io.github.externalvnc.common.BusinessException.Code;
import io.github.externalvnc.common.ConnectionMode;
import io.github.externalvnc.common.ConnectionProfile;
import io.github.externalvnc.common.TailnetAddresses;
import io.github.externalvnc.common.RemoteProtocol;
import io.github.externalvnc.repo.ProfileStore;

public final class SavedProfiles {
    private final ProfileStore store;

    public SavedProfiles(ProfileStore store) { this.store = store; }
    public List<ConnectionProfile> list() { return store.list(); }
    public String defaultId() { return store.defaultId(); }
    public ConnectionProfile find(String id) { return store.find(id); }

    public ConnectionProfile edit(ConnectionProfile old, String name, String host, String portText,
                                  String username, AuthMode mode, ConnectionMode connectionMode) {
        return edit(old, name, host, portText, username, mode, connectionMode,
                old == null ? RemoteProtocol.VNC : old.protocol, old == null ? "" : old.serverCertificateSha256);
    }

    public ConnectionProfile edit(ConnectionProfile old, String name, String host, String portText,
                                  String username, AuthMode mode, ConnectionMode connectionMode,
                                  RemoteProtocol protocol, String pin) {
        if (old != null && old.protocol != protocol) throw new BusinessException(Code.INVALID_PROFILE);
        validateAddress(host, name, username, connectionMode);
        return create(old, name, host, parsePort(portText), username, mode, connectionMode, protocol, pin);
    }

    private static void validateAddress(String host, String name, String username, ConnectionMode connectionMode) {
        if (host.isEmpty() || host.length() > 253 || username.length() > 256 || name.length() > 100)
            throw new BusinessException(Code.INVALID_PROFILE);
        if (connectionMode == ConnectionMode.TAILSCALE && !TailnetAddresses.isSupportedHost(host))
            throw new BusinessException(Code.TAILNET_ADDRESS_INVALID);
    }

    private static int parsePort(String portText) {
        try {
            int port = Integer.parseInt(portText);
            if (port < 1 || port > 65535) throw new NumberFormatException();
            return port;
        } catch (NumberFormatException error) {
            throw new BusinessException(Code.INVALID_PORT, error);
        }
    }

    private static ConnectionProfile create(ConnectionProfile old, String name, String host, int port,
                                            String username, AuthMode mode, ConnectionMode connectionMode,
                                            RemoteProtocol protocol, String pin) {
        try {
            String defaultName = protocol == RemoteProtocol.RDP ? "Windows 连接" : "Mac 连接";
            return new ConnectionProfile(old == null ? UUID.randomUUID().toString() : old.id,
                    name.isEmpty() ? defaultName : name, host, port, username, mode, connectionMode,
                    old == null ? System.currentTimeMillis() : old.createdAt, old == null ? 0 : old.lastConnectedAt,
                    protocol, pin);
        } catch (IllegalArgumentException error) {
            throw new BusinessException(Code.INVALID_PROFILE, error);
        }
    }

    public void save(ConnectionProfile profile) {
        try { store.upsert(profile); }
        catch (RuntimeException error) { throw new BusinessException(Code.PROFILE_SAVE, error); }
    }

    public void markConnected(String id, long time) {
        ConnectionProfile profile = store.find(id);
        if (profile != null && profile.lastConnectedAt != time) save(profile.connectedAt(time));
    }

    public void makeDefault(String id) {
        try { store.makeDefault(id); }
        catch (RuntimeException error) { throw new BusinessException(Code.PROFILE_SAVE, error); }
    }

    public void remove(String id) {
        try { store.remove(id); }
        catch (RuntimeException error) { throw new BusinessException(Code.PROFILE_DELETE, error); }
    }
}
