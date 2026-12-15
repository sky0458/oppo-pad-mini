package io.github.externalvnc.repo.database;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertThrows;

import android.content.Context;
import io.github.externalvnc.common.AuthMode;
import io.github.externalvnc.common.BusinessException;
import io.github.externalvnc.common.ConnectionMode;
import io.github.externalvnc.common.RemoteProtocol;
import io.github.externalvnc.domain.SavedPasswords;
import io.github.externalvnc.domain.SavedProfiles;
import io.github.externalvnc.repo.PasswordStore;
import io.github.externalvnc.service.ProfileService;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 35)
public class RdpProfileTest {
    private final Context context = RuntimeEnvironment.getApplication();

    @Test public void legacyMigratesToVncAndExplicitInvalidMetadataDoesNotDowngrade() {
        context.getSharedPreferences("vnc_profiles_v1", Context.MODE_PRIVATE).edit().putString("profiles",
                "[{\"id\":\"legacy\",\"host\":\"test.example\"},"
                + "{\"id\":\"invalid\",\"protocol\":\"UNKNOWN\"},"
                + "{\"id\":\"badPin\",\"protocol\":\"RDP\",\"host\":\"test.example\",\"port\":3389,\"username\":\"tester\","
                + "\"serverCertificateSha256\":\"wrong\"}]").apply();
        var repository = new ProfileRepository(context);
        assertEquals(RemoteProtocol.VNC, repository.find("legacy").protocol);
        assertNull(repository.find("invalid"));
        assertNull(repository.find("badPin"));
    }

    @Test public void pinSurvivesReloadAndConnectedTimestampWithoutCredentials() {
        var repository = new ProfileRepository(context);
        var profiles = new SavedProfiles(repository);
        var profile = profiles.edit(null, "", "test.example", "3389", "tester", AuthMode.AUTO,
                ConnectionMode.DIRECT, RemoteProtocol.RDP, "A".repeat(64));
        profiles.save(profile);
        profiles.markConnected(profile.id, 42);
        var reloaded = new ProfileRepository(context).find(profile.id);
        assertEquals(RemoteProtocol.RDP, reloaded.protocol);
        assertEquals("a".repeat(64), reloaded.serverCertificateSha256);
        assertEquals(42, reloaded.lastConnectedAt);
        assertThrows(BusinessException.class, () -> profiles.edit(reloaded, "", "test.example", "3389",
                "tester", AuthMode.AUTO, ConnectionMode.DIRECT, RemoteProtocol.VNC, ""));
        assertThrows(BusinessException.class, () -> profiles.edit(null, "", "test.example", "3389",
                "", AuthMode.AUTO, ConnectionMode.DIRECT, RemoteProtocol.RDP, ""));
        assertThrows(BusinessException.class, () -> profiles.edit(null, "", "test.example", "3389",
                "tester", AuthMode.AUTO, ConnectionMode.TAILSCALE, RemoteProtocol.RDP, ""));
    }

    @Test public void changedBindingNeverInheritsRememberedPassword() {
        var passwords = new TestPasswords();
        var service = new ProfileService(new SavedProfiles(new ProfileRepository(context)),
                new SavedPasswords(passwords), null);
        var old = service.save(null, "", "test.example", "3389", "tester", AuthMode.AUTO, ConnectionMode.DIRECT,
                "fixture-secret", true, RemoteProtocol.RDP, "");
        assertThrows(BusinessException.class, () -> service.save(old.id, "", "test.example", "3390", "tester",
                AuthMode.AUTO, ConnectionMode.DIRECT, "", true, RemoteProtocol.RDP, ""));
        assertEquals(3389, service.find(old.id).port);
        assertEquals("fixture-secret", passwords.load(old.id));
        service.save(old.id, "", "test.example", "3389", "tester", AuthMode.AUTO, ConnectionMode.DIRECT,
                "", false, RemoteProtocol.RDP, "F".repeat(64));
        assertEquals("f".repeat(64), service.find(old.id).serverCertificateSha256);
        assertFalse(service.hasPassword(old.id));
    }

    @Test public void movingHpToTailnetDoesNotInheritTheDirectPassword() {
        var passwords = new TestPasswords();
        var service = new ProfileService(new SavedProfiles(new ProfileRepository(context)),
                new SavedPasswords(passwords), null);
        var old = service.save(null, "", "172.29.235.8", "5900", "tester", AuthMode.AUTO, ConnectionMode.DIRECT,
                "fixture-secret", true, RemoteProtocol.APPLE_HP, "");
        assertThrows(BusinessException.class, () -> service.save(old.id, "", "172.29.235.8", "5900",
                "tester", AuthMode.AUTO, ConnectionMode.TAILSCALE, "", true, RemoteProtocol.APPLE_HP, ""));
        assertEquals(ConnectionMode.DIRECT, service.find(old.id).connectionMode);
        service.save(old.id, "", "172.29.235.8", "5900", "tester", AuthMode.AUTO, ConnectionMode.TAILSCALE,
                "", false, RemoteProtocol.APPLE_HP, "");
        assertEquals(ConnectionMode.TAILSCALE, service.find(old.id).connectionMode);
        assertFalse(service.hasPassword(old.id));
    }

    private static final class TestPasswords implements PasswordStore {
        private String password;
        @Override public boolean hasSavedPassword(String id) { return password != null; }
        @Override public String load(String id) { return password; }
        @Override public void save(String id, String entered) { password = entered; }
        @Override public void remove(String id) { password = null; }
    }
}
