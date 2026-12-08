package io.github.externalvnc.service;

import io.github.externalvnc.common.AuthMode;
import io.github.externalvnc.common.ConnectionCredentials;
import io.github.externalvnc.common.ConnectionProfile;
import io.github.externalvnc.domain.SavedPasswords;

/** Resolves connection-time credentials without owning transport or viewer state. */
final class SessionCredentials {
    private SessionCredentials() { }

    static ConnectionCredentials resolve(AuthMode configured, ConnectionCredentials overrides,
                                         ConnectionProfile profile, String profileId, SavedPasswords passwords) {
        AuthMode mode = configured == AuthMode.AUTO && overrides != null && overrides.mode != null
                ? overrides.mode : configured;
        String username = overrides != null && overrides.username != null
                ? overrides.username.trim() : profile.username.trim();
        if (mode == AuthMode.VNC_PASSWORD) username = "";
        return new ConnectionCredentials(mode, username,
                passwords.forConnection(profileId, overrides == null ? null : overrides.password));
    }
}
