package io.github.externalvnc.controller;

import android.content.Context;
import android.content.Intent;
import android.content.res.Configuration;
import android.os.Looper;
import android.view.MotionEvent;
import android.view.View;
import android.widget.EditText;

import androidx.appcompat.app.AlertDialog;
import androidx.core.view.GravityCompat;
import androidx.drawerlayout.widget.DrawerLayout;
import androidx.recyclerview.widget.RecyclerView;

import com.google.android.material.navigation.NavigationView;

import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.util.Collections;

import io.github.externalvnc.R;
import io.github.externalvnc.app.MainActivity;
import io.github.externalvnc.app.VncApplication;
import io.github.externalvnc.common.AuthMode;
import io.github.externalvnc.common.ConnectionProfile;
import io.github.externalvnc.common.ViewerSettings;
import io.github.externalvnc.fixture.LoopbackDesktop;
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
                    .putBoolean("immersiveMouse", false).apply();
            ViewerSettings saved = app(activity).profiles().settings();
            assertEquals(60, saved.targetFps);
            assertEquals(3f, saved.mouseSpeed, 0);
            assertFalse(saved.immersiveMouse);
        }
    }

    @Test public void automaticAuthPromptRetriesAndViewerConfirmsDisconnect() throws Exception {
        try (LoopbackDesktop server = new LoopbackDesktop(null, "fixture");
             ActivityController<MainActivity> main = Robolectric.buildActivity(MainActivity.class).setup()) {
            MainActivity home = main.get();
            VncApplication app = app(home);
            ConnectionProfile profile = app.profiles().save(null, "Fixture", "127.0.0.1",
                    Integer.toString(server.port()), "", AuthMode.AUTO, "", false);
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
                    "", AuthMode.AUTO, "", false);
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
