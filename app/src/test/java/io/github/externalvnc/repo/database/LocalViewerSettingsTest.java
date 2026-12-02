package io.github.externalvnc.repo.database;

import android.content.Context;
import android.content.SharedPreferences;
import io.github.externalvnc.common.QualityMode;
import io.github.externalvnc.common.QualitySettings;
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
        assertFalse(first.directTouch);
        assertEquals(.42f, first.buttonOpacity, .001f);
        assertEquals(3f, first.mouseWheelSpeed, 0);
        assertEquals("AUTO", saved.getString("qualityMode", ""));
        saved.edit().putInt("targetFps", 60).commit();
        assertEquals(first.quality, settings.read().quality);
    }

    @Test public void newAndCorruptSettingsHaveSafeDefaultsAndRoundTripExplicitChoices() {
        assertEquals(QualitySettings.DEFAULT, settings.read().quality);
        saved.edit().putString("qualityMode", "INVALID").putFloat("fastColor", 1f).putInt("directTouch", 0)
                .putBoolean("manualFpsEnabled", true).putInt("manualFps", -1).putString("autoReconnect", "bad")
                .putInt("maxFps", 1234).putFloat("mouseSpeed", Float.NaN).commit();
        assertEquals(QualitySettings.DEFAULT, settings.read().quality);
        assertTrue(settings.read().directTouch);
        assertEquals(2f, settings.read().mouseSpeed, 0);
        var chosen = new QualitySettings(QualityMode.HIGH, 20, 90, QualitySettings.Color.RGB565, false);
        settings.save(settings.read().withQuality(chosen));
        var reopened = new ViewerPreferences(new LocalViewerSettings(RuntimeEnvironment.getApplication()));
        assertEquals(chosen, reopened.read().quality);
    }
}
