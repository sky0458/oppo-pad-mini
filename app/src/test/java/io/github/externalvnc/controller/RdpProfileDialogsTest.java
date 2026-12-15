package io.github.externalvnc.controller;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.robolectric.Shadows.shadowOf;

import android.os.Looper;
import android.widget.EditText;
import androidx.appcompat.app.AlertDialog;
import io.github.externalvnc.R;
import io.github.externalvnc.app.MainActivity;
import io.github.externalvnc.common.AuthMode;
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

    private static EditText input(AlertDialog dialog, int id) {
        return dialog.findViewById(id);
    }
}
