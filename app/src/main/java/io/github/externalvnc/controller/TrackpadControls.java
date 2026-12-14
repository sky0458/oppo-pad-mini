package io.github.externalvnc.controller;

import android.content.Context;
import android.view.View;
import android.widget.LinearLayout;
import android.widget.RadioGroup;
import com.google.android.material.radiobutton.MaterialRadioButton;
import io.github.externalvnc.R;
import io.github.externalvnc.common.TrackpadPinchAction;
import io.github.externalvnc.common.TrackpadSettings;
import io.github.externalvnc.common.TrackpadThreeFingerAction;
import java.util.function.Consumer;

/** Shared Apple trackpad gesture binding selector for Settings and the viewer. */
final class TrackpadControls extends LinearLayout {
    private TrackpadPinchAction pinch;
    private TrackpadThreeFingerAction threeFinger;
    private final Consumer<TrackpadSettings> changed;

    TrackpadControls(Context context, TrackpadSettings initial, Consumer<TrackpadSettings> changed) {
        super(context);
        setOrientation(VERTICAL);
        TrackpadSettings current = initial == null ? TrackpadSettings.DEFAULT : initial;
        this.pinch = current.pinch();
        this.threeFinger = current.threeFinger();
        this.changed = changed;
        addTitle(context, R.string.trackpad_pinch_title);
        addPinchGroup(context);
        addTitle(context, R.string.trackpad_three_finger_title);
        addThreeFingerGroup(context);
    }

    TrackpadSettings settings() {
        return new TrackpadSettings(pinch, threeFinger);
    }

    private void addTitle(Context context, int label) {
        addView(Ui.text(context, context.getText(label),
                com.google.android.material.R.style.TextAppearance_Material3_BodyMedium));
    }

    private void addPinchGroup(Context context) {
        var group = new RadioGroup(context);
        for (TrackpadPinchAction action : TrackpadPinchAction.values()) {
            var button = new MaterialRadioButton(context);
            button.setId(View.generateViewId());
            button.setText(switch (action) {
                case NONE -> R.string.trackpad_pinch_none;
                case COMMAND_ZOOM -> R.string.trackpad_pinch_command_zoom;
                case CTRL_SCROLL -> R.string.trackpad_pinch_ctrl_scroll;
            });
            group.addView(button);
            if (action == pinch) group.check(button.getId());
            button.setOnClickListener(view -> {
                pinch = action;
                changed.accept(settings());
            });
        }
        addView(group);
    }

    private void addThreeFingerGroup(Context context) {
        var group = new RadioGroup(context);
        for (TrackpadThreeFingerAction action : TrackpadThreeFingerAction.values()) {
            var button = new MaterialRadioButton(context);
            button.setId(View.generateViewId());
            button.setText(switch (action) {
                case SPACES -> R.string.trackpad_three_finger_spaces;
                case NAVIGATION -> R.string.trackpad_three_finger_navigation;
                case DISABLED -> R.string.trackpad_three_finger_disabled;
            });
            group.addView(button);
            if (action == threeFinger) group.check(button.getId());
            button.setOnClickListener(view -> {
                threeFinger = action;
                changed.accept(settings());
            });
        }
        addView(group);
    }
}
