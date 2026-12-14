package io.github.externalvnc.repo.database;

import android.content.Context;
import android.content.SharedPreferences;
import io.github.externalvnc.common.EncodingMode;
import io.github.externalvnc.common.KeyboardAppearance;
import io.github.externalvnc.common.QualityMode;
import io.github.externalvnc.common.QualitySettings;
import io.github.externalvnc.common.TouchScrollDirection;
import io.github.externalvnc.domain.ViewerPreferences;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import static org.junit.Assert.*;

@RunWith(RobolectricTestRunner.class)
public class LocalViewerSettingsTest {
    private SharedPreferences saved;
    private ViewerPreferences settings;

    @Before public void setUp() {
        Context app = RuntimeEnvironment.getApplication();
        saved = app.getSharedPreferences("app.MainActivity", Context.MODE_PRIVATE);
        saved.edit().clear().commit();
        settings = new ViewerPreferences(new LocalViewerSettings(app));
    }

    @Test public void legacyFpsAndColorMigrateOnceWithoutRewritingOtherSettings() {
        saved.edit().putInt("targetFps", 90).putBoolean("fastColor", false).putFloat("scrollSpeed", 3f)
                .putFloat("buttonOpacity", .42f).putBoolean("directTouch", false).commit();
        var first = settings.read();
        assertEquals(QualityMode.AUTO, first.quality.mode());
        assertEquals(90, first.quality.fixedFps());
        assertEquals(QualitySettings.Color.RGB888, first.quality.color());
        assertEquals(EncodingMode.AUTO, first.encodingMode);
        assertFalse(first.directTouch);
        assertEquals(.42f, first.buttonOpacity, .001f);
        assertEquals(3f, first.mouseWheelSpeed, 0);
        assertEquals("AUTO", saved.getString("qualityMode", ""));
        saved.edit().putInt("targetFps", 60).commit();
        assertEquals(first.quality, settings.read().quality);
    }

    @Test public void newAndCorruptSettingsHaveSafeDefaultsAndRoundTripExplicitChoices() {
        assertEquals(QualitySettings.DEFAULT, settings.read().quality);
        assertEquals(EncodingMode.AUTO, settings.read().encodingMode);
        saved.edit().putString("qualityMode", "INVALID").putString("encodingMode", "UNKNOWN_CODEC")
                .putFloat("fastColor", 1f).putInt("directTouch", 0)
                .putBoolean("manualFpsEnabled", true).putInt("manualFps", -1).putString("autoReconnect", "bad")
                .putInt("maxFps", 1234).putFloat("mouseSpeed", Float.NaN).commit();
        assertEquals(QualitySettings.DEFAULT, settings.read().quality);
        assertEquals(EncodingMode.AUTO, settings.read().encodingMode);
        assertFalse(settings.read().directTouch);
        assertEquals(2f, settings.read().mouseSpeed, 0);
        var chosen = new QualitySettings(QualityMode.HIGH, 20, 90, QualitySettings.Color.RGB565, false);
        settings.save(settings.read().withQuality(chosen).withEncodingMode(EncodingMode.ZRLE_PREFERRED));
        var reopened = new ViewerPreferences(new LocalViewerSettings(RuntimeEnvironment.getApplication()));
        assertEquals(chosen, reopened.read().quality);
        assertEquals(EncodingMode.ZRLE_PREFERRED, reopened.read().encodingMode);

        // Verify all EncodingMode values round-trip cleanly and v0.12.0 prefs upgrade to AUTO safely.
        for (EncodingMode mode : EncodingMode.values()) {
            settings.save(settings.read().withEncodingMode(mode));
            assertEquals(mode, reopened.read().encodingMode);
        }
        saved.edit().remove("encodingMode").putString("qualityMode", "WEAK_NETWORK").commit();
        var upgraded = reopened.read();
        assertEquals(QualityMode.WEAK_NETWORK, upgraded.quality.mode());
        assertEquals(EncodingMode.AUTO, upgraded.encodingMode);
    }

    @Test public void appleModeAndLocalRenderingSurviveNormalizationAndUnrelatedChanges() {
        var original = settings.read();
        assertEquals(io.github.externalvnc.common.TrackpadPinchAction.NONE, original.trackpad.pinch());
        assertEquals(io.github.externalvnc.common.TrackpadThreeFingerAction.SPACES, original.trackpad.threeFinger());
        var apple = io.github.externalvnc.common.TouchMode.APPLE_TRACKPAD;
        var smooth = io.github.externalvnc.common.RenderProfile.SMOOTH;
        var customTrackpad = new io.github.externalvnc.common.TrackpadSettings(
                io.github.externalvnc.common.TrackpadPinchAction.COMMAND_ZOOM,
                io.github.externalvnc.common.TrackpadThreeFingerAction.NAVIGATION);
        settings.save(original.withModes(apple, smooth).withTrackpad(customTrackpad)
                .withQuality(original.quality).withInput(original.input));
        assertEquals(apple, settings.read().touchMode);
        assertEquals(smooth, settings.read().renderProfile);
        assertEquals(customTrackpad, settings.read().trackpad);
        assertFalse(settings.read().directTouch);
        assertEquals(apple, apple.forOutput(false));
        saved.edit().putString("trackpadPinch", "CORRUPT").putString("trackpadThreeFinger", "BAD").commit();
        assertEquals(io.github.externalvnc.common.TrackpadSettings.DEFAULT, settings.read().trackpad);
    }

    @Test public void touchpadDefaultsAndSavedDirectionSurviveUnrelatedSettingChanges() {
        assertFalse(settings.read().directTouch);
        assertEquals(TouchScrollDirection.NATURAL, settings.read().touchScrollDirection);
        saved.edit().putBoolean("directTouch", true).commit();
        assertFalse(settings.read().directTouch);
        saved.edit().putBoolean("defaultDirectTouch", true).commit();
        var selected = settings.read().withTouchScrollDirection(TouchScrollDirection.TRADITIONAL);
        settings.save(selected.withQuality(QualitySettings.DEFAULT).withEncodingMode(EncodingMode.ZRLE_PREFERRED)
                .withTrafficControl(selected.trafficControl));
        assertTrue(settings.read().directTouch);
        assertEquals(TouchScrollDirection.TRADITIONAL, settings.read().touchScrollDirection);
        saved.edit().putString("touchScrollDirection", "LEGACY_UNKNOWN").commit();
        assertEquals(TouchScrollDirection.NATURAL, settings.read().touchScrollDirection);
    }

    @Test public void keyboardMappingMigratesAndSurvivesOtherSettingsChanges() {
        assertFalse(settings.read().keyboard.swapAltCommand());
        var chosen = settings.read();
        settings.save(chosen.withKeyboard(chosen.keyboard.withSwap(true)));
        assertTrue(settings.read().keyboard.swapAltCommand());
        settings.save(settings.read().withTouchScrollDirection(TouchScrollDirection.TRADITIONAL));
        assertTrue(settings.read().keyboard.swapAltCommand());
        saved.edit().putString("keyboardSwapAltCommand", "invalid").commit();
        assertFalse(settings.read().keyboard.swapAltCommand());
    }

    @Test public void keyboardAppearanceDefaultsAndSurvivesOtherSettingsChanges() {
        assertEquals(KeyboardAppearance.DEFAULT, settings.read().keyboard);
        saved.edit().putFloat("keyboardOpacity", .56f).putFloat("keyboardScale", .74f).commit();
        var chosen = settings.read().withQuality(QualitySettings.DEFAULT).withEncodingMode(EncodingMode.ZRLE_PREFERRED)
                .withTouchScrollDirection(TouchScrollDirection.TRADITIONAL);

        saved.edit().remove("keyboardOpacity").remove("keyboardScale").commit();
        settings.save(chosen);
        assertEquals(new KeyboardAppearance(.56f, .74f), settings.read().keyboard);
        saved.edit().putFloat("keyboardOpacity", Float.NaN).putFloat("keyboardScale", 2f).commit();
        assertEquals(new KeyboardAppearance(.7f, 1f), settings.read().keyboard);
    }

    @Test public void independentRequestRateMigratesLegacyChoicesAndPreservesExplicitAuto() {
        saved.edit().putString("qualityMode", "AUTO").putBoolean("manualFpsEnabled", true)
                .putInt("manualFps", 20).putInt("maxFps", 60).commit();
        var previous = settings.read();
        assertEquals(20, previous.quality.requestFixedFps());
        assertEquals(60, previous.quality.requestMaximumFps());

        var adjusted = previous.quality.withPresentationRate(10, 30).withRequestRate(0, 20);
        settings.save(previous.withQuality(adjusted));
        var reopened = new ViewerPreferences(new LocalViewerSettings(RuntimeEnvironment.getApplication()));
        assertEquals(adjusted, reopened.read().quality);
        assertEquals(10, reopened.read().quality.initialFps());
        assertEquals(20, reopened.read().quality.requestPolicy().initialFps());
        assertEquals(0, reopened.read().quality.requestFixedFps());

        settings.save(previous.withQuality(adjusted.withRequestRate(30, 0)));
        assertEquals(10, reopened.read().quality.initialFps());
        assertEquals(30, reopened.read().quality.requestFixedFps());
        assertEquals(0, reopened.read().quality.requestMaximumFps());
    }

    @Test public void ut35_trafficControlMigrationDefaultsOffAndPreservesExistingSettingsAndLogLevel() {
        Context app = RuntimeEnvironment.getApplication();
        // Simulate v0.14.1 saved preferences + user log level in AppLog prefs
        saved.edit()
                .putString("qualityMode", "BALANCED")
                .putString("encodingMode", "ARD_MVS_PREFERRED")
                .putBoolean("directTouch", false)
                .commit();
        SharedPreferences logPrefs = app.getSharedPreferences("app_diagnostics", Context.MODE_PRIVATE);
        logPrefs.edit().putString("log_level", "DEBUG").commit();

        var upgraded = settings.read();
        assertEquals(QualityMode.BALANCED, upgraded.quality.mode());
        assertEquals(EncodingMode.ARD_MVS_PREFERRED, upgraded.encodingMode);
        assertFalse(upgraded.directTouch);
        assertEquals(io.github.externalvnc.common.TrafficControlPreferences.defaults(), upgraded.trafficControl);
        assertFalse(upgraded.trafficControl.autoEncoding());
        assertFalse(upgraded.trafficControl.weakNetSingleDisplay());
        assertFalse(upgraded.trafficControl.hasSoftBudget());
        assertFalse(upgraded.trafficControl.experimentalApplePushControl());
        assertFalse(upgraded.trafficControl.experimentalRuntimeEncodingSwitch());
        assertEquals("DEBUG", logPrefs.getString("log_level", ""));

        // Round-trip explicit choices
        var custom = new io.github.externalvnc.common.TrafficControlPreferences(true, true, 12.0, true, true);
        settings.save(upgraded.withTrafficControl(custom));
        var reloaded = new ViewerPreferences(new LocalViewerSettings(app)).read();
        assertEquals(custom, reloaded.trafficControl);
        assertEquals("DEBUG", logPrefs.getString("log_level", ""));

        // Corrupt traffic preference types fall back cleanly to safe defaults
        saved.edit()
                .putString("trafficAutoEncoding", "corrupt")
                .putString("trafficSoftBudgetMbPerMin", "NaN")
                .putInt("trafficExperimentalApplePush", 1)
                .commit();
        var recovered = new ViewerPreferences(new LocalViewerSettings(app)).read();
        assertFalse(recovered.trafficControl.autoEncoding());
        assertFalse(recovered.trafficControl.hasSoftBudget());
        assertFalse(recovered.trafficControl.experimentalApplePushControl());
    }
}
