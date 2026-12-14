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
            assertFalse(Boolean.getBoolean("externalvnc.unifiedVulkan"));

            unified.setChecked(true);
            assertTrue(app.unifiedVulkan());
            assertTrue(Boolean.getBoolean("externalvnc.unifiedVulkan"));
            master.setChecked(false);
            assertTrue(app.unifiedVulkan());
            assertFalse(unified.isEnabled());
            assertFalse(Boolean.getBoolean("externalvnc.unifiedVulkan"));
            master.setChecked(true);
            assertTrue(unified.isChecked());
            assertTrue(Boolean.getBoolean("externalvnc.unifiedVulkan"));

            var reopened = new VulkanOutputControls(context, app);
            assertTrue(((MaterialSwitch) reopened.getChildAt(2)).isChecked());
            unified.setChecked(false);
            assertFalse(app.unifiedVulkan());
            assertFalse(Boolean.getBoolean("externalvnc.unifiedVulkan"));
        } finally {
            app.setUnifiedVulkan(oldUnified);
            app.setExperimentalVulkan(oldMaster);
        }
    }
}
