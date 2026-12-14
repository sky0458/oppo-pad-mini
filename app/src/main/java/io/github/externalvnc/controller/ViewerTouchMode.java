package io.github.externalvnc.controller;

import android.widget.Button;
import io.github.externalvnc.R;
import io.github.externalvnc.common.TouchMode;

/** Per-viewer override. Switching outputs never overwrites the saved Pad choice. */
final class ViewerTouchMode {
    TouchMode selected;
    Button standard, apple;

    void restore(String saved) {
        for (TouchMode mode : TouchMode.values()) {
            if (mode.name().equals(saved)) selected = mode;
        }
    }

    void toggleStandard() {
        selected = selected == TouchMode.TOUCHPAD ? TouchMode.DIRECT : TouchMode.TOUCHPAD;
    }

    void toggleApple() {
        selected = selected == TouchMode.APPLE_TRACKPAD ? TouchMode.TOUCHPAD : TouchMode.APPLE_TRACKPAD;
    }

    void apply(TouchpadView view, boolean pad) {
        TouchMode mode = selected.forOutput(pad);
        view.setMode(pad, mode);
        if (apple != null) {
            apple.setText(mode == TouchMode.APPLE_TRACKPAD ? R.string.apple_disable : R.string.apple_enable);
        }
        if (standard != null) {
            standard.setText(switch (mode) {
                case DIRECT -> R.string.direct_touch;
                case TOUCHPAD -> R.string.relative_touch;
                case APPLE_TRACKPAD -> R.string.apple_touch;
            });
            standard.setEnabled(pad);
        }
    }
}
