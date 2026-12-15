package io.github.externalvnc.common;

/** Immutable non-secret metadata. Passwords are stored separately using the profile ID. */
public final class ConnectionProfile {
    public final String id, name, host, username;
    public final int port;
    public final RemoteProtocol protocol;
    public final String serverCertificateSha256;
    public final AuthMode authMode;
    public final ConnectionMode connectionMode;
    public final long createdAt, lastConnectedAt;

    public ConnectionProfile(String id, String name, String host, int port, String username,
                             AuthMode authMode, ConnectionMode connectionMode,
                             long createdAt, long lastConnectedAt) {
        this(id, name, host, port, username, authMode, connectionMode, createdAt, lastConnectedAt,
                RemoteProtocol.VNC, "");
    }

    public ConnectionProfile(String id, String name, String host, int port, String username,
                             AuthMode authMode, ConnectionMode connectionMode,
                             long createdAt, long lastConnectedAt,
                             RemoteProtocol protocol, String serverCertificateSha256) {
        this.protocol = java.util.Objects.requireNonNull(protocol);
        this.serverCertificateSha256 = normalizeCertificatePin(serverCertificateSha256);
        if (protocol == RemoteProtocol.RDP && !validRdpMetadata(host, username, authMode, connectionMode)
                || protocol == RemoteProtocol.VNC && !this.serverCertificateSha256.isEmpty())
            throw new IllegalArgumentException("Invalid protocol metadata");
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

    private static boolean validRdpMetadata(String host, String username, AuthMode authMode, ConnectionMode connectionMode) {
        // AUTO is only the legacy profile field's neutral value; RDP has its own NLA handshake.
        return connectionMode == ConnectionMode.DIRECT && authMode == AuthMode.AUTO
                && !host.trim().isEmpty() && !username.trim().isEmpty();
    }

    public ConnectionProfile connectedAt(long timestamp) {
        return new ConnectionProfile(id, name, host, port, username, authMode, connectionMode,
                createdAt, timestamp, protocol, serverCertificateSha256);
    }

    public static String normalizeCertificatePin(String value) {
        String pin = value == null ? "" : value.trim();
        if (!pin.isEmpty() && !pin.matches("[a-fA-F0-9]{64}"))
            throw new IllegalArgumentException("Invalid certificate SHA-256");
        return pin.toLowerCase(java.util.Locale.ROOT);
    }

    public boolean sameCredentialEndpoint(ConnectionProfile other) {
        return protocol == other.protocol && host.equals(other.host) && port == other.port
                && serverCertificateSha256.equals(other.serverCertificateSha256)
                && username.equals(other.username);
    }

    public String displayLabel() { return name + (host.isEmpty() ? "" : " · " + host); }
}
