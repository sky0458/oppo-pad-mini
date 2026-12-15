package io.github.externalvnc.service;

import java.util.List;
import io.github.externalvnc.common.AuthMode;
import io.github.externalvnc.common.BusinessException;
import io.github.externalvnc.common.ConnectionMode;
import io.github.externalvnc.common.ConnectionProfile;
import io.github.externalvnc.common.RemoteProtocol;
import io.github.externalvnc.domain.SavedProfiles;
import io.github.externalvnc.domain.ViewerPreferences;
import io.github.externalvnc.common.ViewerSettings;
import io.github.externalvnc.domain.SavedPasswords;

public final class ProfileService {
    private final SavedProfiles profiles;
    private final SavedPasswords passwords;
    private final ViewerPreferences preferences;

    public ProfileService(SavedProfiles profiles, SavedPasswords passwords, ViewerPreferences preferences) {
        this.profiles = profiles;
        this.passwords = passwords;
        this.preferences = preferences;
    }

    public ViewerSettings settings() { return preferences.read(); }
    public void saveSettings(ViewerSettings settings) { preferences.save(settings); }
    public List<ConnectionProfile> list() { return profiles.list(); }
    public String defaultId() { return profiles.defaultId(); }
    public boolean hasPassword(String id) { return passwords.has(id); }
    public ConnectionProfile find(String id) { return profiles.find(id); }
    public void makeDefault(String id) { profiles.makeDefault(id); }
    public void markConnected(String id, long time) { profiles.markConnected(id, time); }

    public ConnectionProfile save(String id, String name, String host, String port, String username,
                                  AuthMode mode, ConnectionMode connectionMode, String password,
                                  boolean remember) {
        ConnectionProfile old = profiles.find(id);
        ConnectionProfile updated = profiles.edit(old, name, host, port, username, mode, connectionMode);
        return persist(old, updated, password, remember);
    }

    public ConnectionProfile save(String id, String name, String host, String port, String username,
                                  AuthMode mode, ConnectionMode connectionMode, String password, boolean remember,
                                  RemoteProtocol protocol, String pin) {
        ConnectionProfile old = profiles.find(id);
        ConnectionProfile updated = profiles.edit(old, name, host, port, username, mode, connectionMode, protocol, pin);
        return persist(old, updated, password, remember);
    }

    private ConnectionProfile persist(ConnectionProfile old, ConnectionProfile updated, String password, boolean remember) {
        retireOldEndpointCredentials(old, updated, password, remember);
        profiles.save(updated);
        try {
            passwords.update(updated.id, password, remember);
        } catch (BusinessException error) {
            if (old == null) profiles.remove(updated.id);
            else profiles.save(old);
            throw error;
        }
        return updated;
    }

    private void retireOldEndpointCredentials(ConnectionProfile old, ConnectionProfile updated, String password,
                                              boolean remember) {
        if (old == null || updated.protocol == RemoteProtocol.VNC || updated.sameCredentialEndpoint(old)
                || !passwords.has(old.id)) return;
        if (remember && password.isEmpty()) throw new BusinessException(BusinessException.Code.CREDENTIAL_WRITE);
        // Clear before exposing the new endpoint, even if the profile write later fails.
        passwords.update(old.id, "", false);
    }

    public void delete(String id) {
        ConnectionProfile old = profiles.find(id);
        boolean wasDefault = id.equals(profiles.defaultId());
        profiles.remove(id);
        try {
            passwords.update(id, "", false);
        } catch (BusinessException error) {
            if (old != null) profiles.save(old);
            if (wasDefault) profiles.makeDefault(id);
            throw error;
        }
    }
}
