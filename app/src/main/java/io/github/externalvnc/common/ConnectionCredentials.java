package io.github.externalvnc.common;

/** In-memory overrides for one connection attempt. Null fields request the saved values. */
public final class ConnectionCredentials {
    public final AuthMode mode;
    public final String username;
    public final String password;

    public ConnectionCredentials(AuthMode mode, String username, String password) {
        this.mode = mode;
        this.username = username;
        this.password = password;
    }
}
