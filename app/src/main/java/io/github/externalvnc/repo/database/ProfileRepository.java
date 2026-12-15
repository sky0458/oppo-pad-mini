package io.github.externalvnc.repo.database;

import io.github.externalvnc.common.AuthMode;
import io.github.externalvnc.common.ConnectionMode;
import io.github.externalvnc.common.ConnectionProfile;
import io.github.externalvnc.repo.ProfileStore;
import io.github.externalvnc.common.RemoteProtocol;
import java.util.UUID;
import org.json.JSONObject;

import android.content.Context;
import android.content.SharedPreferences;
import org.json.JSONArray;
import org.json.JSONException;
import java.util.ArrayList;
import java.util.List;

/** Small versioned store for non-secret connection metadata and the default selection. */
public final class ProfileRepository implements ProfileStore {
    private static final String PREF_NAME = "vnc_profiles_v1";
    private final SharedPreferences prefs;
    private List<ConnectionProfile> profiles = new ArrayList<>();
    private String defaultId;

    public ProfileRepository(Context context) {
        prefs = context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE);
        String serialized = prefs.getString("profiles", null);
        if (serialized != null) {
            try {
                JSONArray all = new JSONArray(serialized);
                for (int i = 0; i < Math.min(256, all.length()); i++) {
                    try { profiles.add(fromJson(all.getJSONObject(i))); }
                    catch (JSONException ignored) { /* Preserve readable entries. */ }
                }
            } catch (JSONException ignored) { /* Invalid data: create a starter profile. */ }
        }
        defaultId = prefs.getString("defaultId", "");
        if (serialized == null && profiles.isEmpty()) {
            // Old versions stored only host/port, never the password. Preserve them.
            SharedPreferences previous = context.getSharedPreferences("app.MainActivity", Context.MODE_PRIVATE);
            SharedPreferences legacy = context.getSharedPreferences("MainActivity", Context.MODE_PRIVATE);
            int port;
            try { port = Integer.parseInt(previous.getString("port", legacy.getString("port", "5900"))); }
            catch (NumberFormatException ignored) { port = 5900; }
            if (port < 1 || port > 65535) port = 5900;
            String host = previous.getString("host", legacy.getString("host", ""));
            if (!host.trim().isEmpty()) {
                ConnectionProfile initial = new ConnectionProfile(UUID.randomUUID().toString(),
                        host, host, port, "", AuthMode.AUTO, ConnectionMode.DIRECT,
                        System.currentTimeMillis(), 0);
                profiles.add(initial);
                defaultId = initial.id;
            }
            persist(profiles, defaultId);
        }
        if (!profiles.isEmpty() && find(defaultId) == null) {
            defaultId = profiles.get(0).id;
            persist(profiles, defaultId);
        }
    }

    @Override public synchronized List<ConnectionProfile> list() { return new ArrayList<>(profiles); }

    @Override public synchronized ConnectionProfile find(String id) {
        for (ConnectionProfile item : profiles) if (item.id.equals(id)) return item;
        return null;
    }

    @Override public synchronized String defaultId() { return defaultId; }

    @Override public synchronized void upsert(ConnectionProfile value) {
        List<ConnectionProfile> next = new ArrayList<>(profiles);
        ConnectionProfile old = find(value.id);
        if (old == null) {
            if (next.size() >= 256) throw new IllegalStateException("Too many profiles");
            next.add(value);
        } else next.set(next.indexOf(old), value);
        persist(next, defaultId == null || defaultId.isEmpty() ? value.id : defaultId);
    }

    @Override public synchronized void makeDefault(String id) {
        if (find(id) == null) throw new IllegalArgumentException("Unknown profile");
        persist(profiles, id);
    }

    @Override public synchronized void remove(String id) {
        List<ConnectionProfile> next = new ArrayList<>(profiles);
        next.removeIf(item -> item.id.equals(id));
        String selected = defaultId;
        if (id.equals(selected)) selected = next.isEmpty() ? "" : next.get(0).id;
        persist(next, selected);
    }

    private ConnectionProfile fromJson(JSONObject value) throws JSONException {
        String id = value.getString("id");
        String name = value.optString("name", "新连接");
        String host = value.optString("host", "");
        String username = value.optString("username", "");
        int port = value.optInt("port", 5900);
        if (id.length() < 4 || id.length() > 128 || name.length() > 100 || host.length() > 253
                || username.length() > 256 || port < 1 || port > 65535)
            throw new JSONException("Invalid profile metadata");
        return configured(value, id, name, host, port, username);
    }

    private static ConnectionProfile configured(JSONObject value, String id, String name, String host,
                                                int port, String username) throws JSONException {
        try {
            ConnectionMode connectionMode = value.has("connectionMode")
                    ? ConnectionMode.valueOf(value.getString("connectionMode")) : ConnectionMode.DIRECT;
            RemoteProtocol protocol = value.has("protocol")
                    ? RemoteProtocol.valueOf(value.getString("protocol")) : RemoteProtocol.VNC;
            String pin = value.has("serverCertificateSha256") ? value.getString("serverCertificateSha256") : "";
            if (protocol != RemoteProtocol.VNC && value.getInt("port") != port)
                throw new JSONException("Invalid remote protocol port");
            return new ConnectionProfile(id, name, host, port, username, authMode(value), connectionMode,
                    value.optLong("createdAt", System.currentTimeMillis()), value.optLong("lastConnectedAt", 0),
                    protocol, pin);
        } catch (IllegalArgumentException invalid) {
            JSONException error = new JSONException("Invalid protocol metadata");
            error.initCause(invalid);
            throw error;
        }
    }

    private static AuthMode authMode(JSONObject value) {
        try { return AuthMode.valueOf(value.optString("authMode", "AUTO")); }
        catch (IllegalArgumentException ignored) { return AuthMode.AUTO; }
    }

    private void persist(List<ConnectionProfile> next, String selected) {
        JSONArray all = new JSONArray();
        try {
            for (ConnectionProfile profile : next) all.put(new JSONObject()
                    .put("id", profile.id).put("name", profile.name).put("host", profile.host)
                    .put("port", profile.port).put("username", profile.username)
                    .put("authMode", profile.authMode.name()).put("connectionMode", profile.connectionMode.name())
                    .put("protocol", profile.protocol.name())
                    .put("serverCertificateSha256", profile.serverCertificateSha256).put("createdAt", profile.createdAt)
                    .put("lastConnectedAt", profile.lastConnectedAt));
        } catch (JSONException error) {
            throw new IllegalStateException("Invalid profile data", error);
        }
        if (!prefs.edit().putString("profiles", all.toString())
                .putString("defaultId", selected).commit())
            throw new IllegalStateException("Failed to save profiles");
        profiles = next;
        defaultId = selected;
    }
}
