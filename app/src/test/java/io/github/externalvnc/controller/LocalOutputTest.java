package io.github.externalvnc.controller;

import android.app.Presentation;
import android.content.Intent;
import android.content.res.Configuration;
import android.hardware.display.DisplayManager;
import android.hardware.display.VirtualDisplay;
import android.os.Bundle;
import android.os.Looper;
import android.view.KeyEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowManager;
import android.widget.Button;
import android.widget.Spinner;

import java.util.Arrays;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;

import io.github.externalvnc.R;
import io.github.externalvnc.app.VncApplication;
import io.github.externalvnc.common.AuthMode;
import io.github.externalvnc.common.ConnectionProfile;
import io.github.externalvnc.fixture.LoopbackDesktop;
import io.github.externalvnc.service.SessionService;

import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.android.controller.ActivityController;
import org.robolectric.annotation.Config;
import org.robolectric.annotation.Implementation;
import org.robolectric.annotation.Implements;
import org.robolectric.shadows.ShadowDialog;
import org.robolectric.shadows.ShadowDisplayManager;
import org.robolectric.util.ReflectionHelpers;

import static org.junit.Assert.*;
import static org.robolectric.Shadows.shadowOf;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 35)
public class LocalOutputTest {
    private static Button button(View view, String label) {
        if (view instanceof Button && ((Button) view).getText().toString().equals(label)) return (Button) view;
        if (view instanceof ViewGroup group) {
            for (int i = 0; i < group.getChildCount(); i++) {
                Button match = button(group.getChildAt(i), label);
                if (match != null) return match;
            }
        }
        return null;
    }

    private static void tap(ViewerActivity activity, int label) {
        Button target = button(activity.getWindow().getDecorView(), activity.getString(label));
        assertNotNull(activity.getString(label), target);
        assertTrue(target.performClick());
        shadowOf(Looper.getMainLooper()).idle();
    }

    private static DesktopImage image(ViewerActivity activity) {
        return ReflectionHelpers.getField(activity, "image");
    }

    static void idleUntil(BooleanSupplier condition) throws Exception {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(8);
        while (!condition.getAsBoolean() && System.nanoTime() < deadline) {
            shadowOf(Looper.getMainLooper()).idle();
            Thread.sleep(8);
        }
        assertTrue("Timed out waiting for Android window or server response", condition.getAsBoolean());
    }

    private static Intent connect(LoopbackDesktop server) throws Exception {
        VncApplication app = (VncApplication) RuntimeEnvironment.getApplication();
        ConnectionProfile profile = app.profiles().save(null, "Test", "127.0.0.1",
                Integer.toString(server.port()), "", AuthMode.AUTO, "", false);
        long id = app.sessions().start(profile.id, null);
        idleUntil(() -> app.sessions().state() == SessionService.State.CONNECTED);
        return ViewerActivity.sessionIntent(app, id);
    }

    private static ActivityController<ViewerActivity> showViewer(Intent intent) {
        return Robolectric.buildActivity(ViewerActivity.class, intent).setup().windowFocusChanged(true);
    }

    private static VirtualDisplay plugIn(ViewerActivity activity) {
        DisplayManager displays = activity.getSystemService(DisplayManager.class);
        VirtualDisplay display = displays.createVirtualDisplay("HDMI", 640, 480, 160, null,
                DisplayManager.VIRTUAL_DISPLAY_FLAG_PRESENTATION | DisplayManager.VIRTUAL_DISPLAY_FLAG_OWN_CONTENT_ONLY);
        ShadowDisplayManager.setSupportedModes(display.getDisplay().getDisplayId(),
                activity.getWindowManager().getDefaultDisplay().getMode());
        return display;
    }

    private static void openControls(ViewerActivity activity) {
        assertTrue(activity.findViewById(R.id.session_tools).performClick());
        shadowOf(Looper.getMainLooper()).idle();
    }

    @Implements(Presentation.class)
    public static class RejectedWindow extends ShadowDialog {
        @Implementation @Override protected void show() {
            throw new WindowManager.InvalidDisplayException("Display removed while opening window");
        }
    }

    @Test @Config(shadows = RejectedWindow.class)
    public void presentationRefusalKeepsExistingPadImageAndConnection() throws Exception {
        try (LoopbackDesktop server = new LoopbackDesktop();
             ActivityController<ViewerActivity> window = showViewer(connect(server))) {
            ViewerActivity activity = window.get();
            idleUntil(() -> image(activity).bitmap != null && server.repaints.get() >= 2);
            android.graphics.Bitmap original = image(activity).bitmap;
            int repaints = server.repaints.get();
            VirtualDisplay external = plugIn(activity);
            try {
                Spinner outputs = activity.findViewById(R.id.local_display);
                idleUntil(() -> outputs.getCount() == 2);
                openControls(activity);
                outputs.setSelection(1);
                tap(activity, R.string.apply_output);
                assertEquals(0, outputs.getSelectedItemPosition());
                assertEquals(View.VISIBLE, activity.findViewById(R.id.pad_desktop).getVisibility());
                assertSame(original, image(activity).bitmap);
                assertEquals(1, server.authentications.get());
                assertEquals(repaints, server.repaints.get());
            } finally { external.release(); }
        }
    }

    @Test public void externalDiagnosticsWorkWithoutStartingAVncSession() throws Exception {
        VncApplication app = (VncApplication) RuntimeEnvironment.getApplication();
        try (ActivityController<ViewerActivity> window = showViewer(ViewerActivity.diagnosticsIntent(app))) {
            ViewerActivity activity = window.get();
            VirtualDisplay external = plugIn(activity);
            try {
                Spinner outputs = activity.findViewById(R.id.local_display);
                idleUntil(() -> outputs.getCount() == 2);
                outputs.setSelection(1);
                tap(activity, R.string.hdmi_pattern);
                ExternalPresentation colorBars = ReflectionHelpers.getField(activity, "presentation");
                assertTrue(colorBars.output.frame.showsPattern());
                tap(activity, R.string.input_test);
                assertNull(ReflectionHelpers.getField(activity, "presentation"));
                InputTestPresentation input = ReflectionHelpers.getField(activity, "inputTestPresentation");
                assertTrue(input.isShowing());
                assertEquals(SessionService.State.IDLE, app.sessions().state());
            } finally { external.release(); }
        }
    }

    @Test public void openingSessionControlsReleasesKeysAndBlocksForwarding() throws Exception {
        try (LoopbackDesktop server = new LoopbackDesktop();
             ActivityController<ViewerActivity> window = showViewer(connect(server))) {
            ViewerActivity activity = window.get();
            idleUntil(() -> image(activity).bitmap != null);
            SessionService sessions = ((VncApplication) activity.getApplication()).sessions();
            activity.findViewById(R.id.control_surface).requestFocus();
            assertTrue(activity.dispatchKeyEvent(new KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_SHIFT_LEFT)));
            openControls(activity);
            assertFalse(sessions.key(112, true));
            idleUntil(() -> server.input.size() >= 2);
            assertEquals(Arrays.asList("key 65505 1", "key 65505 0"), server.input);
        }
    }

    @Test public void rotationKeepsSelectedHdmiAndStaleViewerReturnsWithoutSession() throws Exception {
        VirtualDisplay external = null;
        Bundle saved = new Bundle();
        try (LoopbackDesktop server = new LoopbackDesktop()) {
            Intent intent = connect(server);
            try (ActivityController<ViewerActivity> window = showViewer(intent)) {
                ViewerActivity first = window.get();
                idleUntil(() -> image(first).bitmap != null);
                external = plugIn(first);
                Spinner outputs = first.findViewById(R.id.local_display);
                idleUntil(() -> outputs.getCount() == 2);
                openControls(first);
                tap(first, R.string.direct_touch);
                outputs.setSelection(1);
                tap(first, R.string.apply_output);

                Configuration landscape = new Configuration(first.getResources().getConfiguration());
                landscape.orientation = Configuration.ORIENTATION_LANDSCAPE;
                window.configurationChange(landscape);
                ViewerActivity rotated = window.get();
                assertNotSame(first, rotated);
                idleUntil(() -> image(rotated).bitmap != null);
                assertEquals(View.GONE, rotated.findViewById(R.id.pad_desktop).getVisibility());
                assertEquals(1, ((Spinner) rotated.findViewById(R.id.local_display)).getSelectedItemPosition());
                assertEquals(1, server.authentications.get());
                window.saveInstanceState(saved);
            }
            assertTrue(server.disconnected.await(5, TimeUnit.SECONDS));
            try (ActivityController<ViewerActivity> stale = Robolectric.buildActivity(ViewerActivity.class, intent)
                    .create(saved)) {
                assertTrue(stale.get().isFinishing());
                assertNull(stale.get().findViewById(R.id.pad_desktop));
                assertEquals(1, server.authentications.get());
            }
        } finally { if (external != null) external.release(); }
    }

    @Test public void padHdmiHotUnplugAndRotationShareOneStaticDesktop() throws Exception {
        try (LoopbackDesktop server = new LoopbackDesktop();
             ActivityController<ViewerActivity> window = showViewer(connect(server))) {
            ViewerActivity activity = window.get();
            Spinner outputs = activity.findViewById(R.id.local_display);
            assertEquals(1, outputs.getCount());
            assertEquals(0, outputs.getSelectedItemPosition());
            idleUntil(() -> image(activity).bitmap != null && server.repaints.get() >= 2);
            assertEquals(0xffff00ff, image(activity).bitmap.getPixel(7, 3));
            assertEquals(View.VISIBLE, activity.findViewById(R.id.pad_desktop).getVisibility());
            android.graphics.Bitmap original = image(activity).bitmap;
            int repaints = server.repaints.get();

            VirtualDisplay display = plugIn(activity);
            try {
                idleUntil(() -> outputs.getCount() == 2);
                assertEquals(0, outputs.getSelectedItemPosition());
                openControls(activity);
                tap(activity, R.string.direct_touch);
                outputs.setSelection(1);
                tap(activity, R.string.apply_output);
                assertEquals(View.GONE, activity.findViewById(R.id.pad_desktop).getVisibility());
                ExternalPresentation external = ReflectionHelpers.getField(activity, "presentation");
                assertTrue(external.isShowing());
                assertSame(original, ((DesktopImage) ReflectionHelpers.getField(external, "image")).bitmap);
                outputs.setSelection(0);
                tap(activity, R.string.apply_output);
                assertSame(original, image(activity).bitmap);
                outputs.setSelection(1);
                tap(activity, R.string.apply_output);
            } finally { display.release(); }
            idleUntil(() -> activity.findViewById(R.id.pad_desktop).getVisibility() == View.VISIBLE);
            assertSame(original, image(activity).bitmap);
            assertEquals(repaints, server.repaints.get());
            assertEquals(0, outputs.getSelectedItemPosition());

            Configuration landscape = new Configuration(activity.getResources().getConfiguration());
            landscape.orientation = Configuration.ORIENTATION_LANDSCAPE;
            window.configurationChange(landscape);
            ViewerActivity rotated = window.get();
            assertNotSame(activity, rotated);
            idleUntil(() -> image(rotated).bitmap != null && server.repaints.get() > repaints);
            assertEquals(0xffff00ff, image(rotated).bitmap.getPixel(7, 3));
            assertEquals(1, server.authentications.get());
            assertNotNull(button(rotated.getWindow().getDecorView(), rotated.getString(R.string.relative_touch)));
        }
    }
}
