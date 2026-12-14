package io.github.externalvnc.repo.database;

import android.content.Context;
import android.content.SharedPreferences;
import java.util.Map;
import io.github.externalvnc.common.EncodingMode;
import io.github.externalvnc.common.FrameRate;
import io.github.externalvnc.common.KeyboardAppearance;
import io.github.externalvnc.common.InputSettings;
import io.github.externalvnc.common.QualityMode;
import io.github.externalvnc.common.QualitySettings;
import io.github.externalvnc.common.TrafficControlPreferences;
import io.github.externalvnc.common.ViewerSettings;
import io.github.externalvnc.common.TouchMode;
import io.github.externalvnc.common.TrackpadSettings;
import io.github.externalvnc.repo.ViewerSettingsStore;

public final class LocalViewerSettings implements ViewerSettingsStore {
    private final SharedPreferences prefs;
    private final float density;

    public LocalViewerSettings(Context context) {
        // Activity.getPreferences() used MainActivity's package-relative component name.
        prefs = context.getSharedPreferences("app.MainActivity", Context.MODE_PRIVATE);
        density = context.getResources().getDisplayMetrics().density;
    }

    @Override public ViewerSettings read(ViewerSettings defaults) {
        Map<String, ?> values = prefs.getAll();
        boolean legacy = !values.containsKey("qualityMode") && values.containsKey("targetFps");
        QualitySettings quality;
        if (legacy) {
            int old = value(values, "targetFps", FrameRate.DEFAULT);
            boolean fast = value(values, "fastColor", defaults.fastColor);
            boolean oldRate = old == 30 || old == 60 || old == 90;
            quality = new QualitySettings(QualityMode.AUTO, oldRate ? old : FrameRate.DEFAULT, 0,
                    fast ? QualitySettings.Color.RGB565 : QualitySettings.Color.RGB888, true);
            saveQuality(prefs.edit(), quality).apply();
        } else {
            int fixed = value(values, "manualFpsEnabled", false) ? value(values, "manualFps", FrameRate.DEFAULT) : 0;
            int maximum = value(values, "maxFps", 0);
            quality = new QualitySettings(option(values, "qualityMode", defaults.quality.mode()),
                    fixed, maximum, option(values, "colorPreference", defaults.quality.color()),
                    value(values, "autoReconnect", defaults.quality.autoReconnect()),
                    value(values, "requestFixedFps", fixed), value(values, "requestMaximumFps", maximum));
        }
        EncodingMode encodingMode = option(values, "encodingMode", defaults.encodingMode);
        TrafficControlPreferences defTc = defaults.trafficControl == null
                ? TrafficControlPreferences.defaults() : defaults.trafficControl;
        TrafficControlPreferences trafficControl = new TrafficControlPreferences(
                value(values, "trafficAutoEncoding", defTc.autoEncoding()),
                value(values, "trafficWeakNetSingleDisplay", defTc.weakNetSingleDisplay()),
                value(values, "trafficSoftBudgetMbPerMin", (float) defTc.softBudgetMbPerMin()),
                value(values, "trafficExperimentalApplePush", defTc.experimentalApplePushControl()),
                value(values, "trafficExperimentalEncodingSwitch", defTc.experimentalRuntimeEncodingSwitch()),
                value(values, "trafficRecommendSmallerDisplay", defTc.recommendSmallerDisplay()));
        // Older settings saved direct touch even when it was only the factory default.
        TouchMode legacyMode = TouchMode.legacy(value(values, "defaultDirectTouch", defaults.directTouch));
        TrackpadSettings trackpad = new TrackpadSettings(
                option(values, "trackpadPinch", defaults.trackpad.pinch()),
                option(values, "trackpadThreeFinger", defaults.trackpad.threeFinger()));
        return new ViewerSettings(option(values, "touchMode", legacyMode), option(values, "renderProfile", defaults.renderProfile),
                value(values, "immersiveMouse", defaults.immersiveMouse), quality, encodingMode, trafficControl,
                value(values, "cursorScale", defaults.cursorScale), value(values, "buttonOpacity", defaults.buttonOpacity),
                new KeyboardAppearance(value(values, "keyboardOpacity", defaults.keyboard.opacity()),
                        value(values, "keyboardScale", defaults.keyboard.scale()),
                        value(values, "keyboardSwapAltCommand", defaults.keyboard.swapAltCommand())),
                readInput(values, defaults.input), trackpad);
    }

    private InputSettings readInput(Map<String, ?> values, InputSettings defaults) {
        var direction = option(values, "touchScrollDirection", defaults.direction());
        if (values.containsKey("pointerSpeed")) {
            return new InputSettings(value(values, "pointerSpeed", defaults.mouseSpeed()),
                    value(values, "touchpadSpeed", defaults.touchpadSpeed()), value(values, "wheelGain", defaults.wheelSpeed()),
                    value(values, "touchScrollGain", defaults.touchScrollSpeed()),
                    value(values, "pointerAcceleration", defaults.pointerAcceleration()),
                    value(values, "scrollAcceleration", defaults.scrollAcceleration()), direction);
        }
        if (!values.containsKey("mouseSpeed") && !values.containsKey("scrollSpeed")
                && !values.containsKey("touchScrollSpeed") && !values.containsKey("targetFps")) return defaults.withDirection(direction);
        float pointer = oldGain(values, "mouseSpeed", 2f, 4f);
        return new InputSettings(pointer, pointer, oldGain(values, "scrollSpeed", 2.5f, 5f),
                oldGain(values, "touchScrollSpeed", ViewerSettings.DEFAULT_TOUCH_SCROLL_SPEED, 8f) * density,
                false, false, direction);
    }

    private static float oldGain(Map<String, ?> values, String key, float fallback, float maximum) {
        float saved = value(values, key, fallback);
        return Float.isFinite(saved) ? Math.max(.5f, Math.min(maximum, saved)) : fallback;
    }

    @Override public void save(ViewerSettings settings) {
        TrafficControlPreferences tc = settings.trafficControl == null
                ? TrafficControlPreferences.defaults() : settings.trafficControl;
        saveQuality(prefs.edit(), settings.quality)
                .putString("encodingMode", settings.encodingMode.name())
                .putBoolean("trafficAutoEncoding", tc.autoEncoding())
                .putBoolean("trafficWeakNetSingleDisplay", tc.weakNetSingleDisplay())
                .putFloat("trafficSoftBudgetMbPerMin", (float) tc.softBudgetMbPerMin())
                .putBoolean("trafficExperimentalApplePush", tc.experimentalApplePushControl())
                .putBoolean("trafficExperimentalEncodingSwitch", tc.experimentalRuntimeEncodingSwitch())
                .putBoolean("trafficRecommendSmallerDisplay", tc.recommendSmallerDisplay())
                .putString("touchMode", settings.touchMode.name())
                .putString("renderProfile", settings.renderProfile.name())
                .putString("trackpadPinch", settings.trackpad.pinch().name())
                .putString("trackpadThreeFinger", settings.trackpad.threeFinger().name())
                .putBoolean("defaultDirectTouch", settings.directTouch).putBoolean("immersiveMouse", settings.immersiveMouse)
                .putFloat("cursorScale", settings.cursorScale)
                .putFloat("pointerSpeed", settings.input.mouseSpeed()).putFloat("touchpadSpeed", settings.input.touchpadSpeed())
                .putFloat("wheelGain", settings.input.wheelSpeed()).putFloat("touchScrollGain", settings.input.touchScrollSpeed())
                .putBoolean("pointerAcceleration", settings.input.pointerAcceleration())
                .putBoolean("scrollAcceleration", settings.input.scrollAcceleration())
                .putString("touchScrollDirection", settings.input.direction().name())
                .putFloat("keyboardOpacity", settings.keyboard.opacity()).putFloat("keyboardScale", settings.keyboard.scale())
                .putBoolean("keyboardSwapAltCommand", settings.keyboard.swapAltCommand())
                .putFloat("buttonOpacity", settings.buttonOpacity).apply();
    }

    private static SharedPreferences.Editor saveQuality(SharedPreferences.Editor edit, QualitySettings quality) {
        return edit.putString("qualityMode", quality.mode().name())
                .putBoolean("manualFpsEnabled", quality.fixedFps() != 0)
                .putInt("manualFps", quality.fixedFps()).putInt("maxFps", quality.maximumFps())
                .putInt("requestFixedFps", quality.requestFixedFps())
                .putInt("requestMaximumFps", quality.requestMaximumFps())
                .putString("colorPreference", quality.color().name()).putBoolean("autoReconnect", quality.autoReconnect())
                .putInt("targetFps", quality.initialFps()).putBoolean("fastColor", quality.fastColor());
    }

    private static <T> T value(Map<String, ?> values, String key, T fallback) {
        Object value = values.get(key);
        if (!fallback.getClass().isInstance(value)) return fallback;
        @SuppressWarnings("unchecked") T typed = (T) value;
        return typed;
    }

    private static <T extends Enum<T>> T option(Map<String, ?> values, String key, T fallback) {
        try { return Enum.valueOf(fallback.getDeclaringClass(), value(values, key, "")); }
        catch (IllegalArgumentException invalid) { return fallback; }
    }
}
