package io.github.externalvnc.controller;

import android.app.Presentation;
import android.content.Context;
import android.content.Intent;
import android.content.res.Configuration;
import android.hardware.display.DisplayManager;
import android.hardware.display.VirtualDisplay;
import android.os.Bundle;
import android.os.Looper;
import android.os.SystemClock;
import android.view.InputDevice;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowManager;
import android.widget.Button;
import android.widget.Spinner;

import java.util.Arrays;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;

import io.github.externalvnc.R;
import io.github.externalvnc.app.VncApplication;
import io.github.externalvnc.common.AuthMode;
import io.github.externalvnc.common.ConnectionMode;
import io.github.externalvnc.common.ConnectionProfile;
import io.github.externalvnc.common.FrameRefreshState;
import io.github.externalvnc.common.ViewerSettings;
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
        if (label == R.string.apply_output) selectTool(activity, R.id.tools_display);
        else if (label == R.string.quality_show_diagnostics) selectTool(activity, R.id.tools_quality);
        else if (label == R.string.session_redraw || label == R.string.direct_touch || label == R.string.relative_touch)
            selectTool(activity, R.id.tools_operate);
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
                Integer.toString(server.port()), "", AuthMode.AUTO, ConnectionMode.DIRECT, "", false);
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

    private static void selectTool(ViewerActivity activity, int resource) {
        if (activity.findViewById(R.id.connection_menu).getVisibility() != View.VISIBLE) openControls(activity);
        assertTrue(activity.findViewById(resource).performClick());
        shadowOf(Looper.getMainLooper()).idle();
    }

    private static void chooseRemoteDisplay(ViewerActivity activity, int count, int choice) {
        selectTool(activity, R.id.tools_display);
        ViewGroup displays = activity.findViewById(R.id.tools_remote_display_list);
        assertEquals(count, displays.getChildCount());
        if (choice == 0) tap(activity, R.string.tools_display_combined);
        else assertTrue(displays.getChildAt(choice - 1).performClick());
        shadowOf(Looper.getMainLooper()).idle();
    }

    private static void rotate(ActivityController<ViewerActivity> window) {
        Configuration landscape = new Configuration(window.get().getResources().getConfiguration());
        landscape.orientation = Configuration.ORIENTATION_LANDSCAPE;
        window.configurationChange(landscape);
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
            idleUntil(() -> image(activity).bitmap != null);
            assertEquals(1, server.repaints.get());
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

    @Test public void oneHundredProductionOverlayCyclesPreserveFrameAndSession() throws Exception {
        VncApplication app = (VncApplication) RuntimeEnvironment.getApplication();
        try (LoopbackDesktop server = LoopbackDesktop.appleServer();
             ActivityController<ViewerActivity> window = showViewer(connect(server))) {
            ViewerActivity activity = window.get();
            idleUntil(() -> image(activity).bitmap != null && server.subscriptions.get() > 0);
            var root = (SessionSurfaceLayout) activity.findViewById(R.id.pad_desktop).getParent();
            layoutSurface(root);
            var frame = ((DesktopOutput) activity.findViewById(R.id.pad_desktop)).frame;
            drawPadOutput(activity);
            var initialImage = image(activity).bitmap;
            var initialPipeline = app.sessions().pipelineSnapshot();
            int subscriptions = server.subscriptions.get(), repaints = server.repaints.get();
            int width = frame.getWidth(), height = frame.getHeight();
            var viewport = image(activity).viewport(width, height);

            for (int cycle = 0; cycle < 100; cycle++) {
                openControls(activity);
                selectTool(activity, R.id.tools_quality);
                selectTool(activity, R.id.tools_display);
                selectTool(activity, R.id.tools_more);
                assertTrue(activity.findViewById(R.id.tools_close).performClick());
                shadowOf(Looper.getMainLooper()).idleFor(220, TimeUnit.MILLISECONDS);
            }
            layoutSurface(root);
            var current = app.sessions().pipelineSnapshot();
            var after = image(activity).viewport(frame.getWidth(), frame.getHeight());
            assertEquals(width, frame.getWidth());
            assertEquals(height, frame.getHeight());
            assertEquals(viewport.remoteX(width / 3f), after.remoteX(width / 3f));
            assertEquals(viewport.remoteY(height / 3f), after.remoteY(height / 3f));
            assertSame(initialImage, image(activity).bitmap);
            assertEquals(initialPipeline.generation(), current.generation());
            assertEquals(initialPipeline.appliedSequence(), current.appliedSequence());
            assertEquals(initialPipeline.epoch(), current.epoch());
            assertEquals(initialPipeline.outputGeneration(), current.outputGeneration());
            assertEquals(initialPipeline.lastRefreshSentNs(), current.lastRefreshSentNs());
            assertEquals(initialPipeline.lastAppleSubscribeSentNs(), current.lastAppleSubscribeSentNs());
            assertEquals(subscriptions, server.subscriptions.get());
            assertEquals(repaints, server.repaints.get());
            assertEquals(View.GONE, activity.findViewById(R.id.connection_menu).getVisibility());

            openControls(activity);
            shadowOf(Looper.getMainLooper()).idleFor(220, TimeUnit.MILLISECONDS);
            layoutSurface(root);
            touch(root, 80, 240, 240);
            shadowOf(Looper.getMainLooper()).idleFor(220, TimeUnit.MILLISECONDS);
            assertEquals(View.GONE, activity.findViewById(R.id.connection_menu).getVisibility());
            assertTrue(app.sessions().key(97, true));
            assertTrue(app.sessions().key(97, false));
            idleUntil(() -> server.input.contains("key 97 0"));
            assertEquals(List.of("key 97 1", "key 97 0"), server.input);

            openControls(activity);
            shadowOf(Looper.getMainLooper()).idleFor(5_500, TimeUnit.MILLISECONDS);
            assertEquals(View.GONE, activity.findViewById(R.id.connection_menu).getVisibility());
        }
    }

    @Test public void selectsFirstAppleScreenWhenCombinedDesktopNeverCompletes() throws Exception {
        VncApplication app = (VncApplication) RuntimeEnvironment.getApplication();
        app.profiles().saveSettings(app.profiles().settings()
                .withEncodingMode(io.github.externalvnc.common.EncodingMode.ARD_MVS_PREFERRED));
        try (LoopbackDesktop server = LoopbackDesktop.appleServer()) {
            server.advertiseAppleLayout();
            server.sendPartialCombinedFrames();
            server.usePixelCodec(LoopbackDesktop.PixelCodec.ARD_MVS);
            Intent intent = connect(server);
            SessionService sessions = app.sessions();
            idleUntil(() -> sessions.displaySelection().screens().size() == 2);
            assertFalse(sessions.pipelineSnapshot().framebufferComplete());
            assertTrue(server.displaySelections.isEmpty());

            try (ActivityController<ViewerActivity> window = showViewer(intent)) {
                ViewerActivity activity = window.get();
                idleUntil(() -> sessions.displaySelection().selectedOnServer() && image(activity).bitmap != null);
                assertEquals(List.of(LoopbackDesktop.FIRST_DISPLAY), server.displaySelections);
                assertEquals(4, image(activity).bitmap.getWidth());
                assertEquals(0xff949494, image(activity).bitmap.getPixel(0, 0));
                assertTrue(sessions.pipelineSnapshot().framebufferComplete());
                assertEquals(1, server.authentications.get());
            }
        }
    }

    @Test public void swipingToolRailWrapsInBothDirectionsWithoutSelectingCombinedDesktop() throws Exception {
        VncApplication app = (VncApplication) RuntimeEnvironment.getApplication();
        try (LoopbackDesktop server = LoopbackDesktop.appleServer()) {
            server.advertiseAppleLayout();
            server.advertiseCombinedDisplayEntries();
            try (ActivityController<ViewerActivity> window = showViewer(connect(server))) {
                ViewerActivity activity = window.get();
                var sessions = app.sessions();
                waitForSelectedScreen(sessions, (long) LoopbackDesktop.FIRST_DISPLAY);
                long firstGeneration = sessions.pipelineSnapshot().generation();
                long output = sessions.pipelineSnapshot().outputGeneration();
                var root = (SessionSurfaceLayout) activity.findViewById(R.id.pad_desktop).getParent();
                openControls(activity);
                shadowOf(Looper.getMainLooper()).idleFor(220, TimeUnit.MILLISECONDS);
                swipeRail(root, 380, 255);
                waitForSelectedScreen(sessions, (long) LoopbackDesktop.SECOND_DISPLAY);
                swipeRail(root, 380, 255);
                waitForSelectedScreen(sessions, (long) LoopbackDesktop.FIRST_DISPLAY);
                swipeRail(root, 255, 380);
                waitForSelectedScreen(sessions, (long) LoopbackDesktop.SECOND_DISPLAY);
                swipeRail(root, 255, 380);
                waitForSelectedScreen(sessions, (long) LoopbackDesktop.FIRST_DISPLAY);
                assertTrue(activity.findViewById(R.id.tools_operate).isSelected());

                chooseRemoteDisplay(activity, 2, 0);
                waitForSelectedScreen(sessions, null);
                swipeRail(root, 255, 380);
                waitForSelectedScreen(sessions, (long) LoopbackDesktop.SECOND_DISPLAY);
                assertTrue(sessions.pipelineSnapshot().generation() > firstGeneration);
                assertEquals(output, sessions.pipelineSnapshot().outputGeneration());
                assertEquals(4, image(activity).bitmap.getWidth());
                int first = LoopbackDesktop.FIRST_DISPLAY, second = LoopbackDesktop.SECOND_DISPLAY;
                assertEquals(List.of(first, second, first, second, first, 0, second), server.displaySelections);
            }
        }
    }

    private static void swipeRail(View root, int startY, int endY) {
        layoutSurface(root);
        touch(root, root.getWidth() - 20, startY, endY);
    }

    private static void waitForSelectedScreen(SessionService sessions, Long id) throws Exception {
        idleUntil(() -> sessions.displaySelection().selectedOnServer()
                && Objects.equals(id, sessions.displaySelection().selected().displayId()));
    }

    private static void layoutSurface(View root) {
        root.measure(View.MeasureSpec.makeMeasureSpec(850, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(600, View.MeasureSpec.EXACTLY));
        root.layout(0, 0, 850, 600);
    }

    // This fixture's Looper applies the bitmap but does not necessarily run
    // Window traversal. Exercise the real View drawing code before input.
    private static void drawPadOutput(ViewerActivity activity) {
        DesktopOutput output = activity.findViewById(R.id.pad_desktop);
        layoutSurface((View) output.getParent());
        var bitmap = android.graphics.Bitmap.createBitmap(output.frame.getWidth(), output.frame.getHeight(),
                android.graphics.Bitmap.Config.ARGB_8888);
        try {
            output.frame.draw(new android.graphics.Canvas(bitmap));
        } finally {
            bitmap.recycle();
        }
    }

    private static void touch(View root, float x, float start, float end) {
        long time = SystemClock.uptimeMillis();
        dispatchTouch(root, time, MotionEvent.ACTION_DOWN, x, start);
        if (start != end) dispatchTouch(root, time, MotionEvent.ACTION_MOVE, x, end);
        dispatchTouch(root, time, MotionEvent.ACTION_UP, x, end);
    }

    private static void dispatchTouch(View root, long time, int action, float x, float y) {
        MotionEvent event = MotionEvent.obtain(time, time, action, x, y, 0);
        try {
            root.dispatchTouchEvent(event);
        } finally {
            event.recycle();
        }
    }

    @Test public void openingSessionControlsReleasesKeysAndBlocksForwarding() throws Exception {
        Context app = RuntimeEnvironment.getApplication();
        app.getSharedPreferences("app.MainActivity", Context.MODE_PRIVATE).edit().putBoolean("directTouch", true).apply();
        try (LoopbackDesktop server = new LoopbackDesktop();
             ActivityController<ViewerActivity> window = showViewer(connect(server))) {
            ViewerActivity activity = window.get();
            idleUntil(() -> image(activity).bitmap != null);
            assertEquals(.5f, activity.findViewById(R.id.session_tools).getAlpha(), 0);
            assertEquals(View.GONE, activity.findViewById(R.id.connection_menu).getVisibility());
            assertNotNull(button(activity.getWindow().getDecorView(), activity.getString(R.string.relative_touch)));
            selectTool(activity, R.id.session_keyboard);
            View keyboard = activity.findViewById(R.id.tools_onscreen_keyboard);
            tap(activity, R.string.tools_keyboard_open);
            assertEquals(View.VISIBLE, keyboard.getVisibility());
            assertEquals(.7f, keyboard.getAlpha(), 0);
            shadowOf(Looper.getMainLooper()).idleFor(250, TimeUnit.MILLISECONDS);
            selectTool(activity, R.id.session_keyboard);
            tap(activity, R.string.tools_keyboard_close);
            assertEquals(View.GONE, keyboard.getVisibility());
            assertTrue(activity.findViewById(R.id.tools_close).performClick());
            shadowOf(Looper.getMainLooper()).idleFor(250, TimeUnit.MILLISECONDS);
            SessionService sessions = ((VncApplication) activity.getApplication()).sessions();
            activity.findViewById(R.id.control_surface).requestFocus();
            assertFalse(sessions.key('q', true));
            assertTrue(server.input.isEmpty());
            drawPadOutput(activity);
            long now = SystemClock.uptimeMillis();
            assertTrue(activity.dispatchKeyEvent(new KeyEvent(now, now, KeyEvent.ACTION_DOWN,
                    KeyEvent.KEYCODE_SHIFT_LEFT, 0)));
            openControls(activity);
            assertFalse(sessions.key(112, true));
            idleUntil(() -> server.input.size() >= 2);
            assertEquals(Arrays.asList("key 65505 1", "key 65505 0"), server.input);
        }
    }

    @Test public void floatingKeyboardLoadsAppearanceAndKeepsItsDraggedPositionThroughRotation() throws Exception {
        Context app = RuntimeEnvironment.getApplication();
        app.getSharedPreferences("app.MainActivity", Context.MODE_PRIVATE).edit()
                .putFloat("keyboardOpacity", .64f).putFloat("keyboardScale", .68f).apply();
        try (LoopbackDesktop server = new LoopbackDesktop();
             ActivityController<ViewerActivity> window = showViewer(connect(server))) {
            ViewerActivity activity = window.get();
            idleUntil(() -> image(activity).bitmap != null);
            selectTool(activity, R.id.session_keyboard);
            tap(activity, R.string.tools_keyboard_open);
            shadowOf(Looper.getMainLooper()).idleFor(250, TimeUnit.MILLISECONDS);
            View keyboard = activity.findViewById(R.id.tools_onscreen_keyboard);
            View root = (View) keyboard.getParent();
            layoutSurface(root);
            assertEquals(.64f, keyboard.getAlpha(), 0f);
            assertTrue(keyboard.getWidth() > 0 && keyboard.getWidth() < root.getWidth() * .7f);
            View handle = keyboard.findViewById(R.id.tools_keyboard_drag);
            float startX = keyboard.getX(), startY = keyboard.getY();
            float x = startX + handle.getX() + handle.getWidth() / 2f;
            float y = startY + handle.getY() + handle.getHeight() / 2f;
            assertEquals(startX + keyboard.getWidth() / 2f, x, 1f);
            long time = SystemClock.uptimeMillis();
            dispatchTouch(root, time, MotionEvent.ACTION_DOWN, x, y);
            dispatchTouch(root, time, MotionEvent.ACTION_MOVE, x - 100, y - 180);
            dispatchTouch(root, time, MotionEvent.ACTION_UP, x - 100, y - 180);
            assertTrue(keyboard.getX() < startX && keyboard.getY() < startY);
            assertTrue(server.input.isEmpty());

            View grid = ((ViewGroup) keyboard).getChildAt(1);
            var preview = android.graphics.Bitmap.createBitmap(keyboard.getWidth(), keyboard.getHeight(),
                    android.graphics.Bitmap.Config.ARGB_8888);
            try {
                keyboard.draw(new android.graphics.Canvas(preview));
            } finally {
                preview.recycle();
            }
            float escapeX = keyboard.getX() + grid.getX() + grid.getWidth() * .035f;
            float escapeY = keyboard.getY() + grid.getY() + grid.getHeight() / 12f;
            drawPadOutput(activity);
            touch(root, escapeX, escapeY, escapeY);
            idleUntil(() -> server.input.size() == 2);
            assertEquals(List.of("key 65307 1", "key 65307 0"), server.input);

            layoutSurface(root);
            float horizontal = keyboard.getX(), vertical = keyboard.getY();
            rotate(window);
            View restored = window.get().findViewById(R.id.tools_onscreen_keyboard);
            layoutSurface((View) restored.getParent());
            assertEquals(View.VISIBLE, restored.getVisibility());
            assertEquals(horizontal, restored.getX(), 1f);
            assertEquals(vertical, restored.getY(), 1f);
        }
    }

    @Test public void lateLayoutCropsFirstDisplayAndManualChoiceSurvivesRotation() throws Exception {
        VncApplication app = (VncApplication) RuntimeEnvironment.getApplication();
        try (LoopbackDesktop server = new LoopbackDesktop();
             ActivityController<ViewerActivity> window = showViewer(connect(server))) {
            ViewerActivity activity = window.get();
            idleUntil(() -> image(activity).bitmap != null);
            assertEquals(0, image(activity).cropWidth);

            server.advertiseExtendedLayout();
            assertTrue(app.sessions().requestFullRefresh());
            idleUntil(() -> image(activity).cropWidth == 4);
            assertEquals(4, image(activity).cropX);
            assertEquals(4, image(activity).viewport(400, 400).remoteX(0));
            assertEquals(4, app.sessions().getInteractionWidth());

            chooseRemoteDisplay(activity, 2, 2);
            assertEquals(0, image(activity).cropX);
            assertEquals(4, image(activity).cropWidth);
            rotate(window);
            ViewerActivity rotated = window.get();
            assertNotSame(activity, rotated);
            idleUntil(() -> image(rotated).bitmap != null);
            assertEquals(0, image(rotated).viewport(400, 400).remoteX(0));
            assertEquals(4, image(rotated).cropWidth);
            assertEquals(1, server.authentications.get());
        }
    }

    @Test public void hdmiRemovalAndRotationDuringRecoveryKeepOneViewerAndLogicalSession() throws Exception {
        VncApplication app = (VncApplication) RuntimeEnvironment.getApplication();
        try (LoopbackDesktop server = new LoopbackDesktop();
             ActivityController<ViewerActivity> window = showViewer(connect(server))) {
            ViewerActivity activity = window.get();
            idleUntil(() -> image(activity).bitmap != null);
            SessionService sessions = app.sessions();
            long id = sessions.id(), epoch = image(activity).frameEpoch;
            VirtualDisplay external = plugIn(activity);
            try {
                Spinner outputs = activity.findViewById(R.id.local_display);
                idleUntil(() -> outputs.getCount() == 2);
                openControls(activity);
                outputs.setSelection(1);
                tap(activity, R.string.apply_output);
                assertEquals(View.GONE, activity.findViewById(R.id.pad_desktop).getVisibility());
                server.changePixels();
                server.dropClients();
                idleUntil(() -> sessions.state() == SessionService.State.RECONNECT_WAIT);
                assertFalse(sessions.acceptsInput());
                assertNotNull(image(activity).bitmap);
                assertTrue(image(activity).overlay.contains(activity.getString(R.string.session_stale_overlay, "").trim()));
                rotate(window);
                ViewerActivity rotated = window.get();
                assertFalse(rotated.isFinishing());
                assertEquals(id, sessions.id());
                external.release();
                idleUntil(() -> rotated.findViewById(R.id.pad_desktop).getVisibility() == View.VISIBLE);
                if (sessions.state() == SessionService.State.RECONNECT_WAIT) assertTrue(sessions.retryNow());
                idleUntil(() -> image(rotated).frameEpoch > epoch && image(rotated).bitmap != null);
                assertEquals(0xffff0008, image(rotated).bitmap.getPixel(0, 0));
                assertEquals(2, server.authentications.get());
            } finally { external.release(); }
        }
    }

    @Test public void redrawRebuildsTheBitmapAndClearsStallWhenFreshPixelsArrive() throws Exception {
        try (LoopbackDesktop server = new LoopbackDesktop();
             ActivityController<ViewerActivity> window = showViewer(connect(server))) {
            ViewerActivity activity = window.get();
            idleUntil(() -> image(activity).bitmap != null);
            DesktopImage image = image(activity);
            android.graphics.Bitmap previous = image.bitmap;
            long sequence = image.frameSequence;
            assertEquals(0xffff0000, previous.getPixel(0, 0));

            activity.onFrameRefreshState(FrameRefreshState.STALLED);
            assertTrue(image.frameStalled);
            assertSame(previous, image.bitmap);
            server.changePixels();
            openControls(activity);
            tap(activity, R.string.session_redraw);

            idleUntil(() -> image.bitmap != previous && !image.frameStalled
                    && image.bitmap.getPixel(0, 0) == 0xffff0008);
            assertTrue(image.frameSequence > sequence);
            assertEquals(0xffff0008, image.bitmap.getPixel(0, 0));
            DesktopOutput output = activity.findViewById(R.id.pad_desktop);
            android.graphics.Bitmap canvasBitmap = android.graphics.Bitmap.createBitmap(
                    32, 16, android.graphics.Bitmap.Config.ARGB_8888);
            try {
                output.frame.layout(0, 0, 32, 16);
                output.frame.draw(new android.graphics.Canvas(canvasBitmap));
                assertEquals(image.frameSequence, output.frame.lastDrawnFrame());
            } finally {
                canvasBitmap.recycle();
            }
            assertEquals(1, server.authentications.get());
            assertEquals(SessionService.State.CONNECTED,
                    ((VncApplication) activity.getApplication()).sessions().state());
        }
    }

    @Test public void appleLayoutUpgradesCropAndSelectsMenuFirstInsteadOfPrimary() throws Exception {
        VncApplication app = (VncApplication) RuntimeEnvironment.getApplication();
        try (LoopbackDesktop server = LoopbackDesktop.appleServer()) {
            server.advertiseExtendedLayout();
            Intent intent = connect(server);
            idleUntil(() -> app.sessions().getRemoteDisplays().size() == 2);
            try (ActivityController<ViewerActivity> window = showViewer(intent)) {
                ViewerActivity activity = window.get();
                idleUntil(() -> image(activity).cropWidth == 4);
                assertEquals(4, image(activity).cropX);

                server.advertiseAppleLayout();
                assertTrue(app.sessions().requestFullRefresh());
                idleUntil(() -> !server.displaySelections.isEmpty()
                        && image(activity).bitmap.getWidth() == 4);
                assertFalse(app.sessions().getRemoteDisplays().get(0).primary);
                assertTrue(app.sessions().getRemoteDisplays().get(1).primary);
                assertEquals(0, image(activity).cropWidth);
                assertEquals(4, app.sessions().getInteractionWidth());

                rotate(window);
                idleUntil(() -> image(window.get()).bitmap != null);
                assertEquals(4, image(window.get()).bitmap.getWidth());
                assertEquals(1, server.authentications.get());
            }
            assertTrue(server.disconnected.await(5, TimeUnit.SECONDS));
            assertEquals(List.of(LoopbackDesktop.FIRST_DISPLAY), server.displaySelections);
        }
    }

    @Test public void manualFullDesktopBeforeAppleLayoutTakesPriority() throws Exception {
        VncApplication app = (VncApplication) RuntimeEnvironment.getApplication();
        try (LoopbackDesktop server = LoopbackDesktop.appleServer()) {
            try (ActivityController<ViewerActivity> window = showViewer(connect(server))) {
                ViewerActivity activity = window.get();
                idleUntil(() -> image(activity).bitmap != null);
                chooseRemoteDisplay(activity, 0, 0);
                server.advertiseAppleLayout();
                assertTrue(app.sessions().requestFullRefresh());
                idleUntil(() -> ((ViewGroup) activity.findViewById(R.id.tools_remote_display_list))
                        .getChildCount() == 2);
                assertEquals(8, app.sessions().getInteractionWidth());
                assertEquals(0, image(activity).cropWidth);
            }
            assertTrue(server.disconnected.await(5, TimeUnit.SECONDS));
            assertTrue(server.displaySelections.isEmpty());
        }
    }

    @Test public void newSessionUsesSavedOpacityAndIndependentMouseWheelSpeed() throws Exception {
        VncApplication app = (VncApplication) RuntimeEnvironment.getApplication();
        ViewerSettings defaults = app.profiles().settings();
        app.profiles().saveSettings(new ViewerSettings(defaults.directTouch, false, defaults.fastColor,
                defaults.targetFps, defaults.cursorScale, defaults.mouseSpeed, 3f, 8f, .75f));
        try (LoopbackDesktop server = new LoopbackDesktop();
             ActivityController<ViewerActivity> window = showViewer(connect(server))) {
            ViewerActivity activity = window.get();
            assertEquals(.75f, activity.findViewById(R.id.session_tools).getAlpha(), 0);
            assertEquals(View.GONE, activity.findViewById(R.id.connection_menu).getVisibility());
            idleUntil(() -> image(activity).bitmap != null);
            drawPadOutput(activity);
            View surface = activity.findViewById(R.id.control_surface);
            surface.layout(0, 0, 320, 160);
            surface.requestFocus();

            MotionEvent.PointerProperties mouse = new MotionEvent.PointerProperties();
            mouse.id = 0;
            mouse.toolType = MotionEvent.TOOL_TYPE_MOUSE;
            MotionEvent.PointerCoords position = new MotionEvent.PointerCoords();
            position.x = 160;
            position.y = 80;
            position.setAxisValue(MotionEvent.AXIS_VSCROLL, 1f);
            MotionEvent wheel = MotionEvent.obtain(1, 2, MotionEvent.ACTION_SCROLL, 1,
                    new MotionEvent.PointerProperties[]{mouse}, new MotionEvent.PointerCoords[]{position},
                    0, 0, 1, 1, 0, 0, InputDevice.SOURCE_MOUSE, 0);
            try {
                assertTrue(surface.onGenericMotionEvent(wheel));
                // This test measures independent wheel gain, not key-over-wheel preemption.
                // Drain the first gesture before the second input route is exercised.
                idleUntil(() -> server.input.stream().filter(event -> event.startsWith("pointer 8 ")).count() >= 3);
                assertEquals(3, server.input.stream().filter(event -> event.startsWith("pointer 8 ")).count());
                boolean handled = ReflectionHelpers.callInstanceMethod(activity, "handleCapturedPointer",
                        ReflectionHelpers.ClassParameter.from(View.class, surface),
                        ReflectionHelpers.ClassParameter.from(MotionEvent.class, wheel));
                assertTrue(handled);
            } finally {
                wheel.recycle();
            }
            // OutboundScheduler intentionally preempts queued wheel prefixes when a key
            // has waited 8ms. A key cannot serve as a wheel-drain barrier.
            idleUntil(() -> server.input.stream().filter(event -> event.startsWith("pointer 8 ")).count() >= 6);
            assertTrue(app.sessions().key(97, true));
            idleUntil(() -> server.input.contains("key 97 1"));
            assertEquals(6, server.input.stream().filter(event -> event.startsWith("pointer 8 ")).count());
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
                tap(first, R.string.relative_touch);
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
            idleUntil(() -> image(activity).bitmap != null);
            assertEquals(0xffff00ff, image(activity).bitmap.getPixel(7, 3));
            assertEquals(View.VISIBLE, activity.findViewById(R.id.pad_desktop).getVisibility());
            android.graphics.Bitmap original = image(activity).bitmap;
            int repaints = server.repaints.get();

            VirtualDisplay display = plugIn(activity);
            try {
                idleUntil(() -> outputs.getCount() == 2);
                assertEquals(0, outputs.getSelectedItemPosition());
                openControls(activity);
                tap(activity, R.string.relative_touch);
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
            idleUntil(() -> image(rotated).bitmap != null);
            assertEquals(repaints, server.repaints.get());
            assertEquals(0xffff00ff, image(rotated).bitmap.getPixel(7, 3));
            assertEquals(1, server.authentications.get());
            assertNotNull(button(rotated.getWindow().getDecorView(), rotated.getString(R.string.relative_touch)));
        }
    }

    @Test public void encodingSidebarDisplaysObservedEncodingAndDiagnosticsWithoutDisconnecting() throws Exception {
        VncApplication app = (VncApplication) RuntimeEnvironment.getApplication();
        try (LoopbackDesktop server = new LoopbackDesktop();
             ActivityController<ViewerActivity> window = showViewer(connect(server))) {
            ViewerActivity activity = window.get();
            idleUntil(() -> image(activity).bitmap != null
                    && app.sessions().transportStatus().encoding() != null
                    && !app.sessions().transportStatus().encoding().observed().isEmpty());
            selectTool(activity, R.id.tools_quality);
            android.widget.TextView fpsStatus = ReflectionHelpers.getField(activity, "fpsStatus");
            String summary = fpsStatus.getText().toString();
            assertTrue(summary, summary.contains(activity.getString(R.string.encoding_auto)));
            assertTrue(summary, summary.contains("Raw"));

            // Expand diagnostics and confirm RFB application-layer per-encoding section renders.
            tap(activity, R.string.quality_show_diagnostics);
            android.widget.TextView advancedStats = ReflectionHelpers.getField(activity, "advancedStats");
            String diag = advancedStats.getText().toString();
            assertTrue(diag, diag.contains(activity.getString(R.string.encoding_diag_header)));
            assertTrue(diag, diag.contains("Raw"));

            // Changing encoding mode during an active session must NOT silently disconnect.
            app.sessions().changeEncodingMode(io.github.externalvnc.common.EncodingMode.ZRLE_PREFERRED);
            shadowOf(Looper.getMainLooper()).idle();
            assertEquals(SessionService.State.CONNECTED, app.sessions().state());
            assertEquals(1, server.authentications.get());
            assertTrue(fpsStatus.getText().toString().contains(activity.getString(R.string.encoding_pending)));
        }
    }

    @Test public void zrleEncodingSurvivesHdmiSwitchAndActivityRotation() throws Exception {
        // IT-15
        VncApplication app = (VncApplication) RuntimeEnvironment.getApplication();
        app.profiles().saveSettings(app.profiles().settings()
                .withEncodingMode(io.github.externalvnc.common.EncodingMode.ZRLE_PREFERRED));
        try (LoopbackDesktop server = new LoopbackDesktop()) {
            server.usePixelCodec(LoopbackDesktop.PixelCodec.ZRLE);
            try (ActivityController<ViewerActivity> window = showViewer(connect(server))) {
                ViewerActivity activity = window.get();
                idleUntil(() -> image(activity).bitmap != null
                        && app.sessions().transportStatus().encoding() != null
                        && app.sessions().transportStatus().encoding().observed().contains(16));
                assertEquals(0xffff0000, image(activity).bitmap.getPixel(0, 0));
                assertEquals(0xffff00ff, image(activity).bitmap.getPixel(7, 3));

                VirtualDisplay hdmi = plugIn(activity);
                try {
                    Spinner outputs = activity.findViewById(R.id.local_display);
                    idleUntil(() -> outputs.getCount() == 2);
                    openControls(activity);
                    outputs.setSelection(1);
                    tap(activity, R.string.apply_output);
                    assertEquals(View.GONE, activity.findViewById(R.id.pad_desktop).getVisibility());

                    rotate(window);
                    ViewerActivity rotated = window.get();
                    idleUntil(() -> image(rotated).bitmap != null);
                    assertEquals(0xffff0000, image(rotated).bitmap.getPixel(0, 0));
                    assertEquals(0xffff00ff, image(rotated).bitmap.getPixel(7, 3));
                    assertEquals(1, server.authentications.get());
                    assertTrue(app.sessions().transportStatus().encoding().observed().contains(16));
                } finally {
                    hdmi.release();
                }
            }
        }
    }

    @Test public void mvsEncodingSurvivesHdmiSwitchRotationAndDisplaysDiagnostics() throws Exception {
        // IT-18
        VncApplication app = (VncApplication) RuntimeEnvironment.getApplication();
        app.profiles().saveSettings(app.profiles().settings()
                .withEncodingMode(io.github.externalvnc.common.EncodingMode.ARD_MVS_PREFERRED));
        try (LoopbackDesktop server = LoopbackDesktop.appleServer()) {
            server.usePixelCodec(LoopbackDesktop.PixelCodec.ARD_MVS);
            try (ActivityController<ViewerActivity> window = showViewer(connect(server))) {
                ViewerActivity activity = window.get();
                idleUntil(() -> image(activity).bitmap != null
                        && app.sessions().transportStatus().encoding() != null
                        && app.sessions().transportStatus().encoding().observedArdMvs());
                assertEquals(0xff949494, image(activity).bitmap.getPixel(0, 0));
                assertEquals(0xff949494, image(activity).bitmap.getPixel(7, 3));

                // Open sidebar and expanded diagnostics: verify truthful ARD MVS (1011) display
                selectTool(activity, R.id.tools_quality);
                android.widget.TextView fpsStatus = ReflectionHelpers.getField(activity, "fpsStatus");
                assertTrue(fpsStatus.getText().toString().contains("ARD MVS (1011)"));
                tap(activity, R.string.quality_show_diagnostics);
                android.widget.TextView advStats = ReflectionHelpers.getField(activity, "advancedStats");
                assertTrue(advStats.getText().toString().contains("MVS 状态（ARD 1011）"));

                VirtualDisplay hdmi = plugIn(activity);
                try {
                    Spinner outputs = activity.findViewById(R.id.local_display);
                    idleUntil(() -> outputs.getCount() == 2);
                    outputs.setSelection(1);
                    tap(activity, R.string.apply_output);
                    assertEquals(View.GONE, activity.findViewById(R.id.pad_desktop).getVisibility());

                    rotate(window);
                    ViewerActivity rotated = window.get();
                    idleUntil(() -> image(rotated).bitmap != null);
                    assertEquals(0xff949494, image(rotated).bitmap.getPixel(0, 0));
                    assertEquals(1, server.authentications.get());
                    assertTrue(app.sessions().transportStatus().encoding().observedArdMvs());
                } finally {
                    hdmi.release();
                }
            }
        }
    }

    @Test public void padHdmiSwitchDuringRecoveryAndDiagnosticsUi() throws Exception {
        // v0.14.1 IT-13 + FR-12 UI diagnostics verification
        VncApplication app = (VncApplication) RuntimeEnvironment.getApplication();
        try (LoopbackDesktop server = LoopbackDesktop.appleServer();
             ActivityController<ViewerActivity> window = showViewer(connect(server))) {
            ViewerActivity activity = window.get();
            idleUntil(() -> image(activity).bitmap != null
                    && app.sessions().frameSync() == io.github.externalvnc.common.FrameSyncState.SYNCED);

            // Verify sidebar shows frame health and expanded diagnostics shows pipeline section on PAD.
            selectTool(activity, R.id.tools_quality);
            android.widget.TextView fpsStatus = ReflectionHelpers.getField(activity, "fpsStatus");
            assertTrue(fpsStatus.getText().toString(),
                    fpsStatus.getText().toString().contains("画面状态："));
            tap(activity, R.string.quality_show_diagnostics);
            android.widget.TextView advStats = ReflectionHelpers.getField(activity, "advancedStats");
            String padDiag = advStats.getText().toString();
            assertTrue(padDiag, padDiag.contains(activity.getString(R.string.frame_diag_pipeline_header)));
            assertTrue(padDiag, padDiag.contains("PAD #"));
            long padGen = app.sessions().pipelineSnapshot().outputGeneration();

            // Trigger manual refresh/recovery and switch Pad -> HDMI while active.
            VirtualDisplay hdmi = plugIn(activity);
            try {
                Spinner outputs = activity.findViewById(R.id.local_display);
                idleUntil(() -> outputs.getCount() == 2);
                tap(activity, R.string.session_redraw);
                outputs.setSelection(1);
                tap(activity, R.string.apply_output);
                assertEquals(View.GONE, activity.findViewById(R.id.pad_desktop).getVisibility());

                idleUntil(() -> app.sessions().pipelineSnapshot() != null
                        && app.sessions().pipelineSnapshot().outputType()
                                == io.github.externalvnc.common.FramePipelineProgress.OutputType.HDMI
                        && app.sessions().pipelineSnapshot().outputGeneration() > padGen);
                long hdmiGen = app.sessions().pipelineSnapshot().outputGeneration();
                assertNotNull(image(activity).bitmap);
                assertEquals(1, server.authentications.get());
                selectTool(activity, R.id.tools_quality);
                assertTrue(advStats.getText().toString(), advStats.getText().toString().contains("HDMI #"));

                // Unplug HDMI -> falls back cleanly to Pad with new outputGeneration and intact session.
                hdmi.release();
                idleUntil(() -> app.sessions().pipelineSnapshot() != null
                        && app.sessions().pipelineSnapshot().outputType()
                                == io.github.externalvnc.common.FramePipelineProgress.OutputType.PAD
                        && app.sessions().pipelineSnapshot().outputGeneration() > hdmiGen);
                assertEquals(View.VISIBLE, activity.findViewById(R.id.pad_desktop).getVisibility());
                assertNotNull(image(activity).bitmap);
                assertEquals(1, server.authentications.get());
            } finally {
                hdmi.release();
            }
        }
    }

    @Test public void it16_adaptiveTrafficControlUiAndPadHdmiSwitch() throws Exception {
        VncApplication app = (VncApplication) RuntimeEnvironment.getApplication();
        try (LoopbackDesktop server = LoopbackDesktop.appleServer();
             ActivityController<ViewerActivity> window = showViewer(connect(server))) {
            ViewerActivity activity = window.get();
            idleUntil(() -> image(activity).bitmap != null
                    && app.sessions().frameSync() == io.github.externalvnc.common.FrameSyncState.SYNCED);

            // Sidebar always displays traffic consumption estimate & truthful Apple Push default status
            selectTool(activity, R.id.tools_quality);
            android.widget.TextView fpsStatus = ReflectionHelpers.getField(activity, "fpsStatus");
            String sidebar = fpsStatus.getText().toString();
            assertTrue(sidebar, sidebar.contains("预计消耗："));
            assertTrue(sidebar, sidebar.contains(activity.getString(R.string.traffic_sidebar_apple_push_default)));

            // Expand diagnostics -> verify traffic cumulative section and adaptive traffic control section
            tap(activity, R.string.quality_show_diagnostics);
            android.widget.TextView advStats = ReflectionHelpers.getField(activity, "advancedStats");
            String diag = advStats.getText().toString();
            assertTrue(diag, diag.contains(activity.getString(R.string.traffic_diag_header)));
            assertTrue(diag, diag.contains(activity.getString(R.string.traffic_diag_control_header)));

            // Verify QualityControls default-collapsed Advanced Traffic Control section & live toggle
            QualityControls controls = new QualityControls(activity,
                    app.sessions().viewerSettings().quality,
                    app.sessions().viewerSettings().encodingMode,
                    app.sessions().viewerSettings().trafficControl,
                    app.sessions()::changeQuality,
                    app.sessions()::changeEncodingMode,
                    app.sessions()::changeTrafficPreferences,
                    null);
            View panel = ReflectionHelpers.getField(controls, "advancedTrafficPanel");
            assertEquals("Advanced traffic control must be collapsed by default", View.GONE, panel.getVisibility());
            View toggle = ReflectionHelpers.getField(controls, "advancedTrafficToggle");
            toggle.performClick();
            assertEquals(View.VISIBLE, panel.getVisibility());

            // Changing soft budget persists cleanly without disconnecting session
            app.sessions().changeTrafficPreferences(
                    io.github.externalvnc.common.TrafficControlPreferences.defaults().withSoftBudgetMbPerMin(10.0));
            shadowOf(Looper.getMainLooper()).idle();
            assertEquals(10.0, app.sessions().viewerSettings().trafficControl.softBudgetMbPerMin(), 0.01);
            assertEquals(SessionService.State.CONNECTED, app.sessions().state());
            assertEquals(1, server.authentications.get());

            // Pad -> HDMI switch preserves single VNC session and cumulative traffic accounting
            long rxBeforeSwitch = app.sessions().transportStatus().traffic().sessionRxBytes();
            VirtualDisplay hdmi = plugIn(activity);
            try {
                Spinner outputs = activity.findViewById(R.id.local_display);
                idleUntil(() -> outputs.getCount() == 2);
                outputs.setSelection(1);
                tap(activity, R.string.apply_output);
                assertEquals(View.GONE, activity.findViewById(R.id.pad_desktop).getVisibility());
                assertEquals(1, server.authentications.get());
                assertTrue(app.sessions().transportStatus().traffic().sessionRxBytes() >= rxBeforeSwitch);
            } finally {
                hdmi.release();
            }
        }
    }
}
