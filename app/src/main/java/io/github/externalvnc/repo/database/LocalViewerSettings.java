package io.github.externalvnc.repo.database;

import android.content.Context;
import android.content.SharedPreferences;
import io.github.externalvnc.common.ViewerSettings;
import io.github.externalvnc.repo.ViewerSettingsStore;

public final class LocalViewerSettings implements ViewerSettingsStore {
    private final SharedPreferences prefs;

    public LocalViewerSettings(Context context) {
        // Activity.getPreferences() used MainActivity's package-relative component name.
        prefs = context.getSharedPreferences("app.MainActivity", Context.MODE_PRIVATE);
    }

    @Override public ViewerSettings read(ViewerSettings defaults) {
        return new ViewerSettings(prefs.getBoolean("directTouch", defaults.directTouch),
                prefs.getBoolean("immersiveMouse", defaults.immersiveMouse),
                prefs.getBoolean("fastColor", defaults.fastColor), prefs.getInt("targetFps", defaults.targetFps),
                prefs.getFloat("cursorScale", defaults.cursorScale), prefs.getFloat("mouseSpeed", defaults.mouseSpeed),
                prefs.getFloat("scrollSpeed", defaults.mouseWheelSpeed),
                prefs.getFloat("touchScrollSpeed", defaults.touchScrollSpeed),
                prefs.getFloat("buttonOpacity", defaults.buttonOpacity));
    }

    @Override public void save(ViewerSettings settings) {
        prefs.edit().putBoolean("directTouch", settings.directTouch)
                .putBoolean("immersiveMouse", settings.immersiveMouse).putBoolean("fastColor", settings.fastColor)
                .putInt("targetFps", settings.targetFps).putFloat("cursorScale", settings.cursorScale)
                .putFloat("mouseSpeed", settings.mouseSpeed).putFloat("scrollSpeed", settings.mouseWheelSpeed)
                .putFloat("touchScrollSpeed", settings.touchScrollSpeed)
                .putFloat("buttonOpacity", settings.buttonOpacity).apply();
    }
}
