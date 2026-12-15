package io.github.externalvnc.controller;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.robolectric.Shadows.shadowOf;

import android.os.Looper;
import android.view.View;
import android.view.ViewGroup;
import android.widget.TextView;
import android.widget.EditText;
import androidx.appcompat.app.AlertDialog;
import io.github.externalvnc.R;
import io.github.externalvnc.app.MainActivity;
import io.github.externalvnc.common.AuthMode;
import io.github.externalvnc.common.BusinessException;
import io.github.externalvnc.common.ConnectionCredentials;
import io.github.externalvnc.common.ConnectionMode;
import io.github.externalvnc.common.ConnectionProfile;
import io.github.externalvnc.common.RemoteProtocol;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 35)
public class RdpProfileDialogsTest {
    @Test public void changingPinRequiresRetypingRememberedPassword() {
        try (var controller = Robolectric.buildActivity(MainActivity.class).setup()) {
            var profile = new ConnectionProfile("test", "Desk", "test.example", 3389, "tester", AuthMode.AUTO,
                    ConnectionMode.DIRECT, 0, 0, RemoteProtocol.RDP, "");
            var saved = new AtomicReference<String>();
            AlertDialog dialog = ProfileDialogs.editRdp(controller.get(), profile, true,
                    (name, host, port, username, pin, password, remember) -> saved.set(pin));
            dialog.show();
            shadowOf(Looper.getMainLooper()).idle();
            assertEquals("3389", input(dialog, R.id.port).getText().toString());
            assertNull(dialog.findViewById(R.id.connection_mode));
            assertNull(dialog.findViewById(R.id.auth_mode));
            input(dialog, R.id.profile_certificate_pin).setText("A".repeat(64));
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).performClick();
            assertTrue(dialog.isShowing());
            assertNull(saved.get());
            input(dialog, R.id.profile_password).setText("fictional-password");
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).performClick();
            assertFalse(dialog.isShowing());
            assertEquals("a".repeat(64), saved.get());
        }
    }

    @Test public void rdpCredentialPromptNeverAsksForAMacPassword() {
        try (var controller = Robolectric.buildActivity(MainActivity.class).setup()) {
            var activity = controller.get();
            var profile = new ConnectionProfile("test", "Desk", "test.example", 3389, "tester", AuthMode.AUTO,
                    ConnectionMode.DIRECT, 0, 0, RemoteProtocol.RDP, "");
            var saved = new AtomicReference<ConnectionCredentials>();
            var missing = BusinessException.authRequired(AuthMode.AUTO, BusinessException.AuthPhase.PREFLIGHT, false, true);
            AlertDialog dialog = ProfileDialogs.credentials(activity, profile, AuthMode.AUTO, missing, false, saved::set);
            dialog.show();
            shadowOf(Looper.getMainLooper()).idle();
            assertEquals(activity.getText(R.string.connect_rdp), dialog.getButton(AlertDialog.BUTTON_POSITIVE).getText());
            assertEquals(activity.getText(R.string.profile_rdp_username), input(dialog, R.id.username).getHint());
            assertEquals(activity.getText(R.string.profile_rdp_password), input(dialog, R.id.profile_password).getHint());
            View root = dialog.getWindow().getDecorView();
            assertTrue(contains(root, activity.getString(R.string.auth_rdp_missing_password)));
            assertFalse(contains(root, activity.getString(R.string.auth_missing_mac_password)));
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).performClick();
            assertTrue(dialog.isShowing());
            assertNull(saved.get());
            input(dialog, R.id.profile_password).setText("fixture-only");
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).performClick();
            assertEquals("fixture-only", saved.get().password);
            assertFalse(dialog.isShowing());
        }
    }

    @Test public void rdpFailureLabelsDoNotFallBackToVncOrMisidentifyCredentials() {
        assertLabel(BusinessException.Code.RDP_CONNECTION_FAILED, R.string.error_rdp_connection);
        assertLabel(BusinessException.Code.RDP_DNS_FAILED, R.string.error_rdp_dns);
        assertLabel(BusinessException.Code.RDP_TCP_FAILED, R.string.error_rdp_tcp);
        assertLabel(BusinessException.Code.RDP_TLS_FAILED, R.string.error_rdp_tls);
        assertLabel(BusinessException.Code.RDP_NEGOTIATION_FAILED, R.string.error_rdp_negotiation);
        assertLabel(BusinessException.Code.RDP_CERTIFICATE_REJECTED, R.string.error_rdp_certificate);
        assertLabel(BusinessException.Code.RDP_NLA_UNAVAILABLE, R.string.error_rdp_nla_unavailable);
        assertLabel(BusinessException.Code.RDP_AUTHENTICATION_FAILED, R.string.error_rdp_authentication);
        assertLabel(BusinessException.Code.RDP_ACCOUNT_POLICY_DENIED, R.string.error_rdp_account_policy);
        assertLabel(BusinessException.Code.RDP_ACCOUNT_FORMAT_INVALID, R.string.profile_rdp_account_format);
        assertLabel(BusinessException.Code.RDP_SESSION_INIT_FAILED, R.string.error_rdp_session_init);
        assertLabel(BusinessException.Code.RDP_GRAPHICS_INIT_FAILED, R.string.error_rdp_graphics_init);
        assertLabel(BusinessException.Code.CONNECTION_FAILED, R.string.error_connection_failed);
    }

    @Test public void malformedDomainIsNotSavedAndTheValidIdentityIsNotRewritten() {
        try (var controller = Robolectric.buildActivity(MainActivity.class).setup()) {
            var profile = new ConnectionProfile("test", "Desk", "test.example", 3389, "tester", AuthMode.AUTO,
                    ConnectionMode.DIRECT, 0, 0, RemoteProtocol.RDP, "");
            var saved = new AtomicReference<String>();
            AlertDialog dialog = ProfileDialogs.editRdp(controller.get(), profile, false,
                    (name, host, port, user, pin, password, remember) -> saved.set(user));
            dialog.show();
            shadowOf(Looper.getMainLooper()).idle();
            input(dialog, R.id.username).setText("LAB\\");
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).performClick();
            assertTrue(dialog.isShowing());
            assertNull(saved.get());
            input(dialog, R.id.username).setText("LAB\\tester");
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).performClick();
            assertFalse(dialog.isShowing());
            assertEquals("LAB\\tester", saved.get());
        }
    }

    private static void assertLabel(BusinessException.Code code, int label) {
        assertEquals(label, Ui.failureLabel(new BusinessException(code)));
    }

    private static boolean contains(View view, String wanted) {
        if (view instanceof TextView text && wanted.contentEquals(text.getText())) return true;
        if (view instanceof ViewGroup group) {
            for (int i = 0; i < group.getChildCount(); i++) if (contains(group.getChildAt(i), wanted)) return true;
        }
        return false;
    }

    private static EditText input(AlertDialog dialog, int id) {
        return dialog.findViewById(id);
    }
}
