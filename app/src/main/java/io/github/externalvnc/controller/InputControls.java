package io.github.externalvnc.controller;

import android.content.Context;
import android.widget.LinearLayout;
import com.google.android.material.button.MaterialButton;
import com.google.android.material.materialswitch.MaterialSwitch;
import com.google.android.material.slider.Slider;
import io.github.externalvnc.R;
import io.github.externalvnc.common.InputSettings;
import io.github.externalvnc.common.TouchScrollDirection;
import java.util.function.Consumer;

/** Shared live input preferences for Settings and the viewer. */
final class InputControls extends LinearLayout {
    private final Slider mouse, touchpad, wheel, twoFinger;
    private final MaterialSwitch pointerAcceleration, scrollAcceleration;
    private final ScrollDirectionControl direction;
    private final Consumer<InputSettings> changed;
    private boolean resetting;

    InputControls(Context context, InputSettings initial, Consumer<InputSettings> changed) {
        super(context);
        setOrientation(VERTICAL);
        this.changed = changed;
        mouse = gain(R.string.settings_mouse_speed, initial.mouseSpeed(), InputSettings.MAX_POINTER_GAIN);
        touchpad = gain(R.string.settings_touchpad_speed, initial.touchpadSpeed(), InputSettings.MAX_POINTER_GAIN);
        wheel = gain(R.string.settings_scroll_speed, initial.wheelSpeed(), InputSettings.MAX_SCROLL_GAIN);
        twoFinger = gain(R.string.settings_touch_scroll_speed, initial.touchScrollSpeed(), InputSettings.MAX_SCROLL_GAIN);
        pointerAcceleration = toggle(R.string.settings_pointer_acceleration, initial.pointerAcceleration());
        scrollAcceleration = toggle(R.string.settings_scroll_acceleration, initial.scrollAcceleration());
        direction = new ScrollDirectionControl(context, initial.direction(), ignored -> publish());
        addView(direction);
        var reset = new MaterialButton(context, null, com.google.android.material.R.attr.materialButtonOutlinedStyle);
        reset.setText(R.string.settings_reset_input);
        reset.setOnClickListener(view -> reset());
        addView(reset, new LayoutParams(-1, -2));
    }

    private Slider gain(int label, float initial, float max) {
        Context context = getContext();
        var title = Ui.text(context, "", com.google.android.material.R.style.TextAppearance_Material3_BodyMedium);
        var slider = new Slider(context);
        slider.setValueFrom(InputSettings.MIN_GAIN);
        slider.setValueTo(max);
        slider.setValue(initial);
        slider.setContentDescription(context.getText(label));
        slider.setLabelFormatter(value -> context.getString(R.string.settings_multiplier, value));
        updateLabel(title, label, initial);
        slider.addOnChangeListener((view, value, fromUser) -> {
            updateLabel(title, label, value);
            if (fromUser) publish();
        });
        addView(title);
        addView(slider);
        return slider;
    }

    private void updateLabel(android.widget.TextView title, int label, float value) {
        Context context = getContext();
        title.setText(context.getString(R.string.settings_slider_value, context.getText(label),
                context.getString(R.string.settings_multiplier, value)));
    }

    private MaterialSwitch toggle(int label, boolean checked) {
        var control = new MaterialSwitch(getContext());
        control.setText(label);
        control.setMinHeight(Ui.dp(getContext(), 48));
        control.setChecked(checked);
        control.setOnCheckedChangeListener((view, value) -> publish());
        addView(control);
        return control;
    }

    InputSettings settings() {
        return new InputSettings(mouse.getValue(), touchpad.getValue(), wheel.getValue(), twoFinger.getValue(),
                pointerAcceleration.isChecked(), scrollAcceleration.isChecked(),
                direction.getCheckedRadioButtonId() == R.id.touch_scroll_traditional
                        ? TouchScrollDirection.TRADITIONAL : TouchScrollDirection.NATURAL);
    }

    private void reset() {
        resetting = true;
        InputSettings defaults = InputSettings.DEFAULT;
        mouse.setValue(defaults.mouseSpeed());
        touchpad.setValue(defaults.touchpadSpeed());
        wheel.setValue(defaults.wheelSpeed());
        twoFinger.setValue(defaults.touchScrollSpeed());
        pointerAcceleration.setChecked(defaults.pointerAcceleration());
        scrollAcceleration.setChecked(defaults.scrollAcceleration());
        direction.check(R.id.touch_scroll_natural);
        resetting = false;
        publish();
    }

    private void publish() {
        if (!resetting) changed.accept(settings());
    }
}
