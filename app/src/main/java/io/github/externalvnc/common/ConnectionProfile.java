package io.github.externalvnc.common;

/** Immutable non-secret metadata. Passwords are stored separately using the profile ID. */
public final class ConnectionProfile {
    public final String id, name, host, username;
    public final int port;
    public final AuthMode authMode;
    public final ConnectionMode connectionMode;
    public final long createdAt, lastConnectedAt;

    public ConnectionProfile(String id, String name, String host, int port, String username,
                             AuthMode authMode, ConnectionMode connectionMode,
                             long createdAt, long lastConnectedAt) {
        this.id = id;
        this.name = name;
        this.host = host;
        this.port = port;
        this.username = username;
        this.authMode = authMode;
        this.connectionMode = connectionMode;
        this.createdAt = createdAt;
        this.lastConnectedAt = lastConnectedAt;
    }

    public ConnectionProfile connectedAt(long timestamp) {
        return new ConnectionProfile(id, name, host, port, username, authMode, connectionMode,
                createdAt, timestamp);
    }

    public String displayLabel() { return name + (host.isEmpty() ? "" : " · " + host); }
}
