package io.github.externalvnc.controller;

import android.view.ContextThemeWrapper;

import com.google.android.material.materialswitch.MaterialSwitch;

import io.github.externalvnc.R;
import io.github.externalvnc.app.VncApplication;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;

import static org.junit.Assert.*;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 35)
public class VulkanOutputControlsTest {
    @Test public void defaultOptOutAndCpuTogglePreservesOnlyTheNextConnectionPreference() {
        var app = (VncApplication) RuntimeEnvironment.getApplication();
        boolean oldMaster = app.experimentalVulkan(), oldUnified = app.unifiedVulkan();
        try {
            app.setExperimentalVulkan(true);
            assertFalse(app.unifiedVulkan());
            var context = new ContextThemeWrapper(app, R.style.Theme_ExternalVnc);
            var settings = new VulkanOutputControls(context, app);
            var master = (MaterialSwitch) settings.getChildAt(0);
            var unified = (MaterialSwitch) settings.getChildAt(2);
            assertTrue(master.isChecked());
            assertTrue(unified.isEnabled());
            assertFalse(unified.isChecked());
            assertFalse(app.rendererRequest().triesMapped());

            unified.setChecked(true);
            assertTrue(app.unifiedVulkan());
            assertTrue(app.rendererRequest().triesMapped());
            master.setChecked(false);
            assertTrue(app.unifiedVulkan());
            assertFalse(unified.isEnabled());
            assertFalse(app.rendererRequest().allowsVulkan());
            assertFalse(app.rendererRequest().triesMapped());
            master.setChecked(true);
            assertTrue(unified.isChecked());
            assertTrue(app.rendererRequest().triesMapped());

            var reopened = new VulkanOutputControls(context, app);
            assertTrue(((MaterialSwitch) reopened.getChildAt(2)).isChecked());
            unified.setChecked(false);
            assertFalse(app.unifiedVulkan());
            assertFalse(app.rendererRequest().triesMapped());
        } finally {
            app.setUnifiedVulkan(oldUnified);
            app.setExperimentalVulkan(oldMaster);
        }
    }
}
