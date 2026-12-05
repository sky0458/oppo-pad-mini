package io.github.externalvnc.domain;

import io.github.externalvnc.common.EncodingMode;
import io.github.externalvnc.common.KeyboardAppearance;
import io.github.externalvnc.common.QualitySettings;
import io.github.externalvnc.common.ViewerSettings;
import io.github.externalvnc.repo.ViewerSettingsStore;

public final class ViewerPreferences {
    private static final ViewerSettings DEFAULTS = new ViewerSettings(false, true, QualitySettings.DEFAULT,
            EncodingMode.AUTO, 1f, 2f, 2.5f,
            ViewerSettings.DEFAULT_TOUCH_SCROLL_SPEED, ViewerSettings.DEFAULT_BUTTON_OPACITY);
    private final ViewerSettingsStore store;

    public ViewerPreferences(ViewerSettingsStore store) { this.store = store; }

    public ViewerSettings read() { return normalize(store.read(DEFAULTS)); }
    public void save(ViewerSettings settings) { store.save(normalize(settings)); }

    private static ViewerSettings normalize(ViewerSettings value) {
        return new ViewerSettings(value.directTouch, value.immersiveMouse, value.quality,
                value.encodingMode == null ? EncodingMode.AUTO : value.encodingMode,
                value.trafficControl == null
                        ? io.github.externalvnc.common.TrafficControlPreferences.defaults()
                        : value.trafficControl,
                bounded(value.cursorScale, .5f, 2f, DEFAULTS.cursorScale),
                bounded(value.mouseSpeed, .5f, 4f, DEFAULTS.mouseSpeed),
                bounded(value.mouseWheelSpeed, .5f, 5f, DEFAULTS.mouseWheelSpeed),
                bounded(value.touchScrollSpeed, ViewerSettings.MIN_TOUCH_SCROLL_SPEED,
                        ViewerSettings.MAX_TOUCH_SCROLL_SPEED, DEFAULTS.touchScrollSpeed),
                bounded(value.buttonOpacity, ViewerSettings.MIN_BUTTON_OPACITY, 1f, DEFAULTS.buttonOpacity),
                value.touchScrollDirection, new KeyboardAppearance(
                        bounded(value.keyboard.opacity(), KeyboardAppearance.MIN_OPACITY, 1f, DEFAULTS.keyboard.opacity()),
                        bounded(value.keyboard.scale(), KeyboardAppearance.MIN_SCALE, 1f, DEFAULTS.keyboard.scale())));
    }

    private static float bounded(float value, float min, float max, float fallback) {
        return Float.isFinite(value) ? Math.max(min, Math.min(max, value)) : fallback;
    }
}
