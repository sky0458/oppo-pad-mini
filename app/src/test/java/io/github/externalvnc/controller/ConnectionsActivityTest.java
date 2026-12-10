package io.github.externalvnc.controller;

import android.content.Context;
import android.content.ClipboardManager;
import android.content.Intent;
import android.content.res.Configuration;
import android.os.Looper;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.widget.EditText;

import androidx.appcompat.app.AlertDialog;
import androidx.core.view.GravityCompat;
import androidx.drawerlayout.widget.DrawerLayout;
import androidx.recyclerview.widget.RecyclerView;

import com.google.android.material.navigation.NavigationView;
import com.google.android.material.slider.Slider;
import com.google.android.material.textfield.MaterialAutoCompleteTextView;

import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.util.Collections;

import io.github.externalvnc.R;
import io.github.externalvnc.app.MainActivity;
import io.github.externalvnc.app.VncApplication;
import io.github.externalvnc.common.AuthMode;
import io.github.externalvnc.common.BusinessException;
import io.github.externalvnc.common.ConnectionMode;
import io.github.externalvnc.common.ConnectionProfile;
import io.github.externalvnc.common.ViewerSettings;
import io.github.externalvnc.fixture.LoopbackDesktop;
import io.github.externalvnc.repo.database.ProfileRepository;
import io.github.externalvnc.service.SessionService;

import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.android.controller.ActivityController;
import org.robolectric.annotation.Config;
import org.robolectric.shadows.ShadowActivity;
import org.robolectric.shadows.ShadowDialog;
import org.robolectric.util.ReflectionHelpers;

import static io.github.externalvnc.controller.LocalOutputTest.idleUntil;
import static org.junit.Assert.*;
import static org.robolectric.Shadows.shadowOf;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 35)
public class ConnectionsActivityTest {
    private static void layout(MainActivity activity) {
        View content = activity.findViewById(android.R.id.content);
        content.measure(View.MeasureSpec.makeMeasureSpec(840, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(1040, View.MeasureSpec.EXACTLY));
        content.layout(0, 0, 840, 1040);
        shadowOf(Looper.getMainLooper()).idle();
    }

    private static AlertDialog dialog() {
        return (AlertDialog) ShadowDialog.getLatestDialog();
    }

    private static EditText field(AlertDialog dialog, int id) {
        EditText result = dialog.findViewById(id);
        assertNotNull(result);
        return result;
    }

    private static void submit(AlertDialog dialog) {
        shadowOf(Looper.getMainLooper()).idle();
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).performClick();
        shadowOf(Looper.getMainLooper()).idle();
    }

    private static VncApplication app(MainActivity activity) { return (VncApplication) activity.getApplication(); }

    private static RecyclerView list(MainActivity activity) { return activity.findViewById(R.id.connection_list); }

    private static void touch(View target, int action, float x, float y) {
        MotionEvent event = MotionEvent.obtain(1, 2, action, x, y, 0);
        assertTrue(target.dispatchTouchEvent(event));
        event.recycle();
    }

    private static void tapFirstProfile(MainActivity activity) {
        layout(activity);
        RecyclerView.ViewHolder card = list(activity).findViewHolderForAdapterPosition(0);
        assertNotNull(card);
        assertTrue(card.itemView.performClick());
    }

    @Test public void coldStartOpensManagementAndDrawerHasTwoDestinations() {
        try (ActivityController<MainActivity> window = Robolectric.buildActivity(MainActivity.class).setup()) {
            MainActivity activity = window.get();
            layout(activity);
            assertNull(activity.findViewById(R.id.pad_desktop));
            assertEquals(0, list(activity).getAdapter().getItemCount());
            NavigationView navigation = activity.findViewById(R.id.navigation_items);
            DrawerLayout drawer = activity.findViewById(R.id.navigation_drawer);
            assertEquals(2, navigation.getMenu().size());
            assertTrue(navigation.getMenu().findItem(R.id.navigation_home).isChecked());
            drawer.openDrawer(GravityCompat.START, false);
            assertTrue(drawer.isDrawerOpen(GravityCompat.START));
            navigation.getMenu().performIdentifierAction(R.id.navigation_settings, 0);
            assertTrue(navigation.getMenu().findItem(R.id.navigation_settings).isChecked());
            assertFalse(activity.findViewById(R.id.add_connection).isShown());
            drawer.closeDrawer(GravityCompat.START, false);
            activity.getOnBackPressedDispatcher().onBackPressed();
            assertTrue(activity.findViewById(R.id.add_connection).isShown());
        }
    }

    @Test public void draggingAddDoesNotOpenFormAndPlacementSurvivesRotation() {
        try (ActivityController<MainActivity> window = Robolectric.buildActivity(MainActivity.class).setup()) {
            MainActivity activity = window.get();
            layout(activity);
            DraggableAddButton add = activity.findViewById(R.id.add_connection);
            assertTrue(add.getWidth() > 0);
            float originalX = add.getX(), originalY = add.getY();
            touch(add, MotionEvent.ACTION_DOWN, add.getWidth() / 2f, add.getHeight() / 2f);
            touch(add, MotionEvent.ACTION_MOVE, -180f, -240f);
            touch(add, MotionEvent.ACTION_UP, -180f, -240f);
            shadowOf(Looper.getMainLooper()).idle();
            assertNull(ShadowDialog.getLatestDialog());
            assertTrue(add.getX() >= 0 && add.getX() < originalX);
            assertTrue(add.getY() >= 0 && add.getY() < originalY);

            Configuration landscape = new Configuration(activity.getResources().getConfiguration());
            landscape.orientation = Configuration.ORIENTATION_LANDSCAPE;
            window.configurationChange(landscape);
            MainActivity rotated = window.get();
            layout(rotated);
            DraggableAddButton moved = rotated.findViewById(R.id.add_connection);
            assertEquals(add.horizontal(), moved.horizontal(), .001f);
            assertEquals(add.vertical(), moved.vertical(), .001f);
            moved.performClick();
            assertTrue(dialog().isShowing());
        }
    }

    @Test public void addValidateQueryEditAndDeleteProfile() {
        try (ActivityController<MainActivity> window = Robolectric.buildActivity(MainActivity.class).setup()) {
            MainActivity activity = window.get();
            layout(activity);
            activity.findViewById(R.id.add_connection).performClick();
            AlertDialog editor = dialog();
            assertEquals("5900", field(editor, R.id.port).getText().toString());
            field(editor, R.id.profile_name).setText("Studio");
            field(editor, R.id.host).setText("studio.local");
            field(editor, R.id.port).setText("65536");
            submit(editor);
            assertTrue(editor.isShowing());
            assertTrue(app(activity).profiles().list().isEmpty());
            field(editor, R.id.port).setText("5900");
            submit(editor);
            assertFalse(editor.isShowing());
            assertEquals(1, list(activity).getAdapter().getItemCount());
            ConnectionProfile profile = app(activity).profiles().list().get(0);
            assertEquals(AuthMode.AUTO, profile.authMode);
            assertEquals(ConnectionMode.DIRECT, profile.connectionMode);

            EditText search = activity.findViewById(R.id.connection_search);
            search.setText("other");
            assertEquals(0, list(activity).getAdapter().getItemCount());
            search.setText("STUDIO.LOCAL");
            assertEquals(1, list(activity).getAdapter().getItemCount());

            ReflectionHelpers.callInstanceMethod(activity, "openProfileEditor",
                    ReflectionHelpers.ClassParameter.from(ConnectionProfile.class, profile));
            field(dialog(), R.id.profile_name).setText("Lab");
            submit(dialog());
            assertEquals("Lab", app(activity).profiles().find(profile.id).name);
            ReflectionHelpers.callInstanceMethod(activity, "confirmDelete",
                    ReflectionHelpers.ClassParameter.from(ConnectionProfile.class, profile));
            submit(dialog());
            assertTrue(app(activity).profiles().list().isEmpty());
            assertEquals(0, list(activity).getAdapter().getItemCount());
        }
    }

    @Test public void upgradePreservesActivityPreferenceNamespace() {
        try (ActivityController<MainActivity> window = Robolectric.buildActivity(MainActivity.class).setup()) {
            MainActivity activity = window.get();
            activity.getPreferences(Context.MODE_PRIVATE).edit()
                    .putInt("targetFps", 60).putFloat("mouseSpeed", 3f)
                    .putFloat("scrollSpeed", 3.5f)
                    .putBoolean("immersiveMouse", false).apply();
            ViewerSettings saved = app(activity).profiles().settings();
            assertEquals(60, saved.targetFps);
            assertEquals(3f, saved.mouseSpeed, 0);
            assertEquals(3.5f, saved.mouseWheelSpeed, 0);
            assertEquals(4f, saved.touchScrollSpeed, 0);
            assertEquals(.5f, saved.buttonOpacity, 0);
            assertFalse(saved.immersiveMouse);
        }
    }

    @Test public void opacityAndTouchScrollSettingsPersistWhenReopeningSettings() {
        float opacity, speed;
        try (ActivityController<MainActivity> window = Robolectric.buildActivity(MainActivity.class).setup()) {
            MainActivity activity = window.get();
            openSettings(activity);
            Slider buttons = settingsSlider(activity, R.string.settings_button_opacity);
            Slider scrolling = settingsSlider(activity, R.string.settings_touch_scroll_speed);
            assertEquals(20f, buttons.getValueFrom(), 0);
            assertEquals(100f, buttons.getValueTo(), 0);
            assertEquals(50f, buttons.getValue(), 0);
            assertEquals(.25f, scrolling.getValueFrom(), 0);
            assertEquals(96f, scrolling.getValueTo(), 0);
            assertEquals(96f, settingsSlider(activity, R.string.settings_scroll_speed).getValueTo(), 0);
            assertEquals(8f, scrolling.getValue(), 0);

            KeyEvent right = new KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_DPAD_RIGHT);
            assertTrue(buttons.onKeyDown(right.getKeyCode(), right));
            assertTrue(scrolling.onKeyDown(right.getKeyCode(), right));
            // Exercise persistence above the previous 48x cap via real user input.
            scrolling.setValue(48f);
            assertTrue(scrolling.onKeyDown(right.getKeyCode(), right));
            opacity = buttons.getValue();
            speed = scrolling.getValue();
            assertTrue(opacity > 50f);
            assertTrue(speed > 48f);
        }
        try (ActivityController<MainActivity> window = Robolectric.buildActivity(MainActivity.class).setup()) {
            MainActivity activity = window.get();
            openSettings(activity);
            assertEquals(opacity, settingsSlider(activity, R.string.settings_button_opacity).getValue(), 0);
            assertEquals(speed, settingsSlider(activity, R.string.settings_touch_scroll_speed).getValue(), 0);
            assertEquals(5f, settingsSlider(activity, R.string.settings_scroll_speed).getValue(), 0);
        }
    }

    @Test public void aboutCopiesTheIdentityPackagedInTheApk() {
        try (ActivityController<MainActivity> window = Robolectric.buildActivity(MainActivity.class).setup()) {
            MainActivity activity = window.get();
            openSettings(activity);
            var info = app(activity).buildInfo();
            assertEquals(io.github.externalvnc.BuildConfig.VERSION_NAME, info.versionName());
            assertEquals(io.github.externalvnc.BuildConfig.VERSION_CODE, info.versionCode());
            assertFalse(info.buildTime().equals("UNKNOWN"));
            var about = findButton(activity.getWindow().getDecorView(), activity.getString(R.string.about_app));
            assertNotNull(about);
            assertTrue(about.performClick());
            var copy = findButton(dialog().getWindow().getDecorView(), activity.getString(R.string.about_copy_diagnostics));
            assertNotNull(copy);
            assertTrue(copy.performClick());
            ClipboardManager clipboard = activity.getSystemService(ClipboardManager.class);
            assertEquals(info.diagnosticSummary(), clipboard.getPrimaryClip().getItemAt(0).getText());
            assertTrue(app(activity).diagnostics().exportName().contains(info.shortCommit()));
        }
    }

    @Test public void encodingModeSettingsPersistWhenReopeningSettings() {
        try (ActivityController<MainActivity> window = Robolectric.buildActivity(MainActivity.class).setup()) {
            MainActivity activity = window.get();
            openSettings(activity);
            String initialLabel = activity.getString(R.string.encoding_value,
                    activity.getString(R.string.encoding_auto));
            android.widget.Button encodingButton = findButton(activity.getWindow().getDecorView(), initialLabel);
            assertNotNull(encodingButton);
            assertTrue(encodingButton.performClick());
            shadowOf(Looper.getMainLooper()).idle();
            AlertDialog picker = dialog();
            assertNotNull(picker);
            android.widget.ListView list = picker.getListView();
            assertEquals(5, list.getCount());
            assertEquals(activity.getString(R.string.encoding_ard_mvs),
                    list.getAdapter().getItem(io.github.externalvnc.common.EncodingMode.ARD_MVS_PREFERRED.ordinal()));
            assertTrue(list.performItemClick(null, io.github.externalvnc.common.EncodingMode.ARD_MVS_PREFERRED.ordinal(),
                    list.getItemIdAtPosition(io.github.externalvnc.common.EncodingMode.ARD_MVS_PREFERRED.ordinal())));
            shadowOf(Looper.getMainLooper()).idle();
            assertEquals(io.github.externalvnc.common.EncodingMode.ARD_MVS_PREFERRED,
                    app(activity).profiles().settings().encodingMode);
        }
        try (ActivityController<MainActivity> window = Robolectric.buildActivity(MainActivity.class).setup()) {
            MainActivity activity = window.get();
            openSettings(activity);
            String persistedLabel = activity.getString(R.string.encoding_value,
                    activity.getString(R.string.encoding_ard_mvs));
            assertNotNull(findButton(activity.getWindow().getDecorView(), persistedLabel));
        }
    }

    private static android.widget.Button findButton(View view, String label) {
        if (view instanceof android.widget.Button btn && label.equals(btn.getText().toString())) return btn;
        if (view instanceof ViewGroup group) {
            for (int i = 0; i < group.getChildCount(); i++) {
                android.widget.Button match = findButton(group.getChildAt(i), label);
                if (match != null) return match;
            }
        }
        return null;
    }

    private static void openSettings(MainActivity activity) {
        NavigationView navigation = activity.findViewById(R.id.navigation_items);
        assertTrue(navigation.getMenu().performIdentifierAction(R.id.navigation_settings, 0));
        layout(activity);
    }

    private static Slider settingsSlider(MainActivity activity, int label) {
        String name = activity.getString(label);
        Slider result = slider(activity.getWindow().getDecorView(), name);
        assertNotNull(name, result);
        return result;
    }

    private static Slider slider(View view, String name) {
        if (view instanceof Slider control && android.text.TextUtils.equals(name, control.getContentDescription()))
            return control;
        if (view instanceof ViewGroup group) {
            for (int i = 0; i < group.getChildCount(); i++) {
                Slider result = slider(group.getChildAt(i), name);
                if (result != null) return result;
            }
        }
        return null;
    }

    @Test public void upgradesSavedProfilesAsDirectWithoutChangingMetadata() {
        try (ActivityController<MainActivity> window = Robolectric.buildActivity(MainActivity.class).setup()) {
            Context context = window.get();
            context.getSharedPreferences("vnc_profiles_v1", Context.MODE_PRIVATE).edit()
                    .putString("defaultId", "existing")
                    .putString("profiles", """
                            [{"id":"existing","name":"Studio","host":"studio.local","port":5901,
                              "username":"fixture","authMode":"MAC_ACCOUNT","createdAt":42,"lastConnectedAt":60}]
                            """).commit();
            ProfileRepository store = new ProfileRepository(context);
            ConnectionProfile old = store.find("existing");
            assertEquals(ConnectionMode.DIRECT, old.connectionMode);
            assertEquals(AuthMode.MAC_ACCOUNT, old.authMode);
            assertEquals("fixture", old.username);
            assertEquals("studio.local", old.host);
            assertEquals(5901, old.port);
            assertEquals(42, old.createdAt);
            assertEquals(60, old.lastConnectedAt);
            assertEquals("existing", store.defaultId());
        }
    }

    @Test public void tailnetProfileValidatesHostPersistsMethodAndShowsMissingVpn() throws Exception {
        try (ActivityController<MainActivity> window = Robolectric.buildActivity(MainActivity.class).setup()) {
            MainActivity activity = window.get();
            activity.findViewById(R.id.add_connection).performClick();
            AlertDialog editor = dialog();
            MaterialAutoCompleteTextView mode = editor.findViewById(R.id.connection_mode);
            assertNotNull(mode);
            mode.setText(activity.getString(R.string.connection_tailscale), false);
            mode.getOnItemClickListener().onItemClick(null, null, ConnectionMode.TAILSCALE.ordinal(), 0);
            field(editor, R.id.host).setText("studio.local");
            submit(editor);
            assertTrue(editor.isShowing());
            assertTrue(app(activity).profiles().list().isEmpty());
            field(editor, R.id.host).setText("192.168.50.25");
            submit(editor);
            assertFalse(editor.isShowing());
            ProfileRepository store = new ProfileRepository(activity);
            ConnectionProfile profile = store.list().get(0);
            assertEquals(ConnectionMode.TAILSCALE, profile.connectionMode);
            assertEquals("192.168.50.25", profile.host);
            assertEquals(5900, profile.port);
            app(activity).profiles().markConnected(profile.id, 123);
            assertEquals(ConnectionMode.TAILSCALE, new ProfileRepository(activity).find(profile.id).connectionMode);

            tapFirstProfile(activity);
            idleUntil(() -> app(activity).sessions().state() == SessionService.State.FAILED && dialog().isShowing());
            assertEquals(BusinessException.Code.TAILNET_VPN_UNAVAILABLE, app(activity).sessions().failure().code());
            assertEquals(activity.getString(R.string.open_tailscale),
                    dialog().getButton(AlertDialog.BUTTON_POSITIVE).getText().toString());
            assertNull(shadowOf(activity).getNextStartedActivityForResult());
        }
    }

    @Test public void automaticAuthPromptRetriesAndViewerConfirmsDisconnect() throws Exception {
        try (LoopbackDesktop server = new LoopbackDesktop(null, "fixture");
             ActivityController<MainActivity> main = Robolectric.buildActivity(MainActivity.class).setup()) {
            MainActivity home = main.get();
            VncApplication app = app(home);
            ConnectionProfile profile = app.profiles().save(null, "Fixture", "127.0.0.1",
                    Integer.toString(server.port()), "", AuthMode.AUTO, ConnectionMode.DIRECT, "", false);
            main.pause().resume();
            tapFirstProfile(home);
            idleUntil(() -> app.sessions().state() == SessionService.State.FAILED && dialog().isShowing());
            AlertDialog prompt = dialog();
            assertNull(prompt.findViewById(R.id.username));
            assertFalse(app.sessions().acceptsInput());
            field(prompt, R.id.profile_password).setText("fixture");
            submit(prompt);
            idleUntil(() -> app.sessions().state() == SessionService.State.CONNECTED);
            ShadowActivity.IntentForResult launched = shadowOf(home).getNextStartedActivityForResult();
            assertNotNull(launched);
            Intent intent = launched.intent;
            assertEquals(ViewerActivity.class.getName(), intent.getComponent().getClassName());
            assertEquals(Collections.singleton(ViewerActivity.EXTRA_SESSION_ID), intent.getExtras().keySet());
            assertFalse(app.profiles().hasPassword(profile.id));
            assertEquals(AuthMode.AUTO, app.profiles().find(profile.id).authMode);
            try (ActivityController<ViewerActivity> remote = Robolectric.buildActivity(ViewerActivity.class, intent)
                    .setup().windowFocusChanged(true)) {
                remote.get().getOnBackPressedDispatcher().onBackPressed();
                assertEquals(SessionService.State.CONNECTED, app.sessions().state());
                submit(dialog());
                assertTrue(remote.get().isFinishing());
                assertEquals(SessionService.State.DISCONNECTED, app.sessions().state());
            }
            assertEquals(1, server.authentications.get());
            assertTrue(home.findViewById(R.id.add_connection).isShown());
        }
    }

    @Test public void cancellingConnectingKeepsManagementOpenAndClosesAttempt() throws Exception {
        try (ServerSocket listener = new ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"));
             ActivityController<MainActivity> main = Robolectric.buildActivity(MainActivity.class).setup()) {
            listener.setSoTimeout(5000);
            MainActivity home = main.get();
            VncApplication app = app(home);
            app.profiles().save(null, "Fixture", "127.0.0.1", Integer.toString(listener.getLocalPort()),
                    "", AuthMode.AUTO, ConnectionMode.DIRECT, "", false);
            main.pause().resume();
            tapFirstProfile(home);
            try (Socket pending = listener.accept()) {
                pending.setSoTimeout(5000);
                assertEquals(SessionService.State.CONNECTING, app.sessions().state());
                dialog().getButton(AlertDialog.BUTTON_NEGATIVE).performClick();
                shadowOf(Looper.getMainLooper()).idle();
                assertEquals(-1, pending.getInputStream().read());
                assertEquals(SessionService.State.DISCONNECTED, app.sessions().state());
                assertNull(shadowOf(home).getNextStartedActivityForResult());
            }
        }
    }
}
