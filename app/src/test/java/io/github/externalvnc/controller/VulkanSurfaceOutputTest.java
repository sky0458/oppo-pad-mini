package io.github.externalvnc.controller;

import android.content.Context;
import io.github.externalvnc.app.VncApplication;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;
import static org.junit.Assert.*;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 35)
public class VulkanSurfaceOutputTest {
    @Test public void defaultVulkanIsEnabledWithoutPreferenceAndRespectsExplicitCpuOptOut() {
        var app = (VncApplication) RuntimeEnvironment.getApplication();
        var preferences = app.getSharedPreferences("diagnostics", Context.MODE_PRIVATE);
        String key = "experimental_vulkan_presentation";
        boolean wasPresent = preferences.contains(key);
        boolean previous = app.experimentalVulkan();
        try {
            preferences.edit().remove(key).apply();
            assertTrue(app.experimentalVulkan());
            var image = new DesktopImage();
            var output = new DesktopOutput(app, image, error -> { throw new AssertionError(error); },
                    (view, sequence) -> { });
            assertTrue(((NativeSurfaceOutput) output.getChildAt(0)).gpuMode());
            app.setExperimentalVulkan(false);
            assertFalse(app.experimentalVulkan());
            var cpu = new DesktopOutput(app, new DesktopImage(), error -> { throw new AssertionError(error); },
                    (view, sequence) -> { });
            assertFalse(((NativeSurfaceOutput) cpu.getChildAt(0)).gpuMode());
            assertTrue(image.vulkan.enabled());
        } finally {
            if (wasPresent) app.setExperimentalVulkan(previous);
            else preferences.edit().remove(key).apply();
        }
    }

    @Test public void changingExperimentalPolicyUsesNewSurfaceViewAndKeepsOverlayLayers() {
        var app = (VncApplication) RuntimeEnvironment.getApplication();
        boolean previous = app.experimentalVulkan();
        try {
            app.setExperimentalVulkan(true);
            var image = new DesktopImage();
            image.nativeMode = true;
            image.nativeWidth = 320;
            image.nativeHeight = 160;
            var output = new DesktopOutput(app, image, error -> { throw new AssertionError(error); },
                    (view, sequence) -> { });
            output.layout(0, 0, 320, 160);
            var first = (NativeSurfaceOutput) output.getChildAt(0);
            assertTrue(first.gpuMode());
            image.vulkan.disable();
            output.redraw();
            var second = (NativeSurfaceOutput) output.getChildAt(0);
            assertNotSame(first, second);
            assertFalse(second.gpuMode());
            assertSame(output.frame, output.getChildAt(1));
            assertSame(output.cursor, output.getChildAt(2));
            assertEquals(3, output.getChildCount());
        } finally {
            app.setExperimentalVulkan(previous);
        }
    }

    @Test public void pauseReplacesGpuSurfaceWithoutDisablingExperimentAndLeavesCpuAlone() {
        var app = (VncApplication) RuntimeEnvironment.getApplication();
        boolean previous = app.experimentalVulkan();
        try {
            app.setExperimentalVulkan(true);
            var image = new DesktopImage();
            var output = new DesktopOutput(app, image, error -> { throw new AssertionError(error); },
                    (view, sequence) -> { });
            var first = (NativeSurfaceOutput) output.getChildAt(0);
            assertTrue(output.retireGpuForPause());
            var next = (NativeSurfaceOutput) output.getChildAt(0);
            assertNotSame(first, next);
            assertTrue(next.gpuMode());
            assertTrue(image.vulkan.enabled());
            assertSame(output.frame, output.getChildAt(1));
            assertSame(output.cursor, output.getChildAt(2));

            app.setExperimentalVulkan(false);
            var cpu = new DesktopOutput(app, new DesktopImage(), error -> { throw new AssertionError(error); },
                    (view, sequence) -> { });
            var cpuView = cpu.getChildAt(0);
            assertFalse(cpu.retireGpuForPause());
            assertSame(cpuView, cpu.getChildAt(0));
        } finally {
            app.setExperimentalVulkan(previous);
        }
    }

    @Test public void invalidatedFlightReplacesOnlyItsOwnSurfaceWithoutDisablingCompute() {
        var app = (VncApplication) RuntimeEnvironment.getApplication();
        boolean previous = app.experimentalVulkan();
        try {
            app.setExperimentalVulkan(true);
            var image = new DesktopImage();
            var output = new DesktopOutput(app, image, error -> { throw new AssertionError(error); },
                    (view, sequence) -> { });
            var first = (NativeSurfaceOutput) output.getChildAt(0);
            output.gpuInvalidated(first);
            var next = (NativeSurfaceOutput) output.getChildAt(0);
            assertNotSame(first, next);
            assertTrue(next.gpuMode());
            assertTrue(image.vulkan.enabled());
            output.gpuInvalidated(first);
            assertSame(next, output.getChildAt(0));
            assertSame(output.frame, output.getChildAt(1));
            assertSame(output.cursor, output.getChildAt(2));
        } finally {
            app.setExperimentalVulkan(previous);
        }
    }

    @Test public void recoverableWsiRebuildIsBoundedPerTransportAndGeometry() {
        var app = (VncApplication) RuntimeEnvironment.getApplication();
        boolean previous = app.experimentalVulkan();
        try {
            app.setExperimentalVulkan(true);
            var output = new DesktopOutput(app, new DesktopImage(), error -> { throw new AssertionError(error); },
                    (view, sequence) -> { });
            var first = (NativeSurfaceOutput) output.getChildAt(0);
            first.bindFrame(1, 2, 1);
            output.gpuSurfaceChanged(first);
            var next = (NativeSurfaceOutput) output.getChildAt(0);
            assertNotSame(first, next);
            assertTrue(next.gpuMode());
            next.bindFrame(1, 3, 1);
            output.gpuSurfaceChanged(next);
            var retry = (NativeSurfaceOutput) output.getChildAt(0);
            assertTrue(retry.gpuMode());
            retry.bindFrame(1, 3, 2);
            output.gpuSurfaceChanged(retry);
            assertFalse(((NativeSurfaceOutput) output.getChildAt(0)).gpuMode());
        } finally {
            app.setExperimentalVulkan(previous);
        }
    }

    @Test public void rebuildNativeOutputConfiguresFreshSurfaceBeforeNotifyAndClearsBinding() {
        var app = (VncApplication) RuntimeEnvironment.getApplication();
        boolean previous = app.experimentalVulkan();
        try {
            app.setExperimentalVulkan(true);
            var image = new DesktopImage();
            image.nativeMode = true;
            image.nativeWidth = 320;
            image.nativeHeight = 160;
            var notified = new boolean[1];
            var configuredBeforeNotify = new boolean[1];
            var outputHolder = new DesktopOutput[1];
            var output = new DesktopOutput(app, image, error -> { throw new AssertionError(error); },
                    (view, sequence) -> { }, () -> {
                        notified[0] = true;
                        configuredBeforeNotify[0] = outputHolder[0].getChildAt(0).getVisibility()
                                == android.view.View.VISIBLE;
                    });
            outputHolder[0] = output;
            var activity = org.robolectric.Robolectric.buildActivity(android.app.Activity.class).setup().get();
            activity.setContentView(output);
            output.layout(0, 0, 320, 160);
            var first = (NativeSurfaceOutput) output.getChildAt(0);
            var presenter = new ViewerFramePresenter(null, image, () -> output, () -> { }, () -> { },
                    error -> { throw new AssertionError(error); });
            assertTrue(presenter.rebuildNativeOutput());
            assertTrue(notified[0]);
            assertTrue(configuredBeforeNotify[0]);
            assertNotSame(first, output.getChildAt(0));
            assertTrue(image.vulkan.enabled());
        } finally {
            app.setExperimentalVulkan(previous);
        }
    }

    @Test public void freshGpuViewRejectsModeChangeBeforeAnyNativeCall() {
        Context context = RuntimeEnvironment.getApplication();
        var view = new NativeSurfaceOutput(context, true, source -> { }, (source, reason) -> { }, source -> { });
        var geometry = new NativeSurfaceGeometry(0, 0, 4, 5, 0, 0, 4, 5);
        assertFalse(view.requiresFresh(true, geometry));
        assertTrue(view.requiresFresh(false, geometry));
        view.dispose();
    }

    @Test public void gpuTextureIdentityDoesNotSurviveEpochGenerationOrRevisionChange() {
        Context context = RuntimeEnvironment.getApplication();
        var view = new NativeSurfaceOutput(context, true, source -> { }, (source, reason) -> { }, source -> { });
        assertFalse(view.requiresFreshFrame(7, 2, 10));
        view.bindFrame(7, 2, 10);
        assertFalse(view.requiresFreshFrame(7, 2, 10));
        assertTrue(view.requiresFreshFrame(8, 2, 10));
        assertTrue(view.requiresFreshFrame(7, 3, 10));
        assertTrue(view.requiresFreshFrame(7, 2, 11));
        view.bindFrame(8, 3, 11);
        assertTrue(view.requiresFreshFrame(8, 3, 11));
        view.dispose();
        var cpu = new NativeSurfaceOutput(context, false, source -> { }, (source, reason) -> { }, source -> { });
        cpu.bindFrame(7, 2, 10);
        assertFalse(cpu.requiresFreshFrame(8, 3, 11));
        cpu.dispose();
    }
}
