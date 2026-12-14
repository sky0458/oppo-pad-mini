package io.github.externalvnc.domain;

import io.github.externalvnc.common.EncodingMode;
import io.github.externalvnc.common.KeyboardAppearance;
import io.github.externalvnc.common.InputSettings;
import io.github.externalvnc.common.TrafficControlPreferences;
import io.github.externalvnc.common.QualitySettings;
import io.github.externalvnc.common.ViewerSettings;
import io.github.externalvnc.repo.ViewerSettingsStore;

public final class ViewerPreferences {
    private static final ViewerSettings DEFAULTS = new ViewerSettings(false, true, QualitySettings.DEFAULT,
            EncodingMode.AUTO, TrafficControlPreferences.defaults(), 1f, ViewerSettings.DEFAULT_BUTTON_OPACITY,
            KeyboardAppearance.DEFAULT, InputSettings.DEFAULT);
    private final ViewerSettingsStore store;

    public ViewerPreferences(ViewerSettingsStore store) { this.store = store; }

    public ViewerSettings read() { return normalize(store.read(DEFAULTS)); }
    public void save(ViewerSettings settings) { store.save(normalize(settings)); }

    private static ViewerSettings normalize(ViewerSettings value) {
        return new ViewerSettings(value.touchMode, value.renderProfile, value.immersiveMouse, value.quality,
                value.encodingMode == null ? EncodingMode.AUTO : value.encodingMode,
                value.trafficControl == null
                        ? io.github.externalvnc.common.TrafficControlPreferences.defaults()
                        : value.trafficControl,
                bounded(value.cursorScale, 0f, 2f, DEFAULTS.cursorScale),
                bounded(value.buttonOpacity, ViewerSettings.MIN_BUTTON_OPACITY, 1f, DEFAULTS.buttonOpacity),
                new KeyboardAppearance(
                        bounded(value.keyboard.opacity(), KeyboardAppearance.MIN_OPACITY, 1f, DEFAULTS.keyboard.opacity()),
                        bounded(value.keyboard.scale(), KeyboardAppearance.MIN_SCALE, 1f, DEFAULTS.keyboard.scale()),
                        value.keyboard.swapAltCommand()),
                value.input, value.trackpad);
    }

    private static float bounded(float value, float min, float max, float fallback) {
        return Float.isFinite(value) ? Math.max(min, Math.min(max, value)) : fallback;
    }
}
