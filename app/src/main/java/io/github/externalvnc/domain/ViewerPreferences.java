package io.github.externalvnc.domain;

import io.github.externalvnc.common.ViewerSettings;
import io.github.externalvnc.repo.ViewerSettingsStore;

public final class ViewerPreferences {
    private static final ViewerSettings DEFAULTS = new ViewerSettings(true, true, true, 30, 1f, 2f, 2.5f);
    private final ViewerSettingsStore store;

    public ViewerPreferences(ViewerSettingsStore store) { this.store = store; }

    public ViewerSettings read() { return normalize(store.read(DEFAULTS)); }
    public void save(ViewerSettings settings) { store.save(normalize(settings)); }

    private static ViewerSettings normalize(ViewerSettings value) {
        return new ViewerSettings(value.directTouch, value.immersiveMouse, value.fastColor,
                value.targetFps == 60 || value.targetFps == 90 ? value.targetFps : DEFAULTS.targetFps,
                bounded(value.cursorScale, 2f, DEFAULTS.cursorScale), bounded(value.mouseSpeed, 4f, DEFAULTS.mouseSpeed),
                bounded(value.scrollSpeed, 5f, DEFAULTS.scrollSpeed));
    }

    private static float bounded(float value, float max, float fallback) {
        return Float.isFinite(value) ? Math.max(.5f, Math.min(max, value)) : fallback;
    }
}
