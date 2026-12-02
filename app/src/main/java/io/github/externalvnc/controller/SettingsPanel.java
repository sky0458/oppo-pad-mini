package io.github.externalvnc.controller;

import android.content.Context;
import android.widget.LinearLayout;
import android.widget.ScrollView;

import com.google.android.material.button.MaterialButton;
import com.google.android.material.dialog.MaterialAlertDialogBuilder;
import com.google.android.material.materialswitch.MaterialSwitch;
import com.google.android.material.slider.LabelFormatter;
import com.google.android.material.slider.Slider;

import java.util.function.Consumer;

import io.github.externalvnc.R;
import io.github.externalvnc.common.ViewerSettings;

final class SettingsPanel extends ScrollView {
    private static final int[] FPS_VALUES = {30, 60, 90};
    private final LinearLayout settings;
    private final Consumer<ViewerSettings> onChanged;
    private final MaterialSwitch fastColor, directTouch, immersiveMouse;
    private final Slider mouseSpeed, mouseWheelSpeed, touchScrollSpeed, cursorScale, buttonOpacity;
    private final MaterialButton accessibilityButton;
    private int fps;

    SettingsPanel(Context context, ViewerSettings initial, Consumer<ViewerSettings> changed,
                  Runnable accessibility, Runnable externalTest, Runnable feedback) {
        super(context);
        onChanged = changed;
        settings = Ui.column(context);
        int padding = Ui.dp(context, 20);
        settings.setPadding(padding, 0, padding, padding);
        addView(settings, new LayoutParams(-1, -2));

        section(R.string.settings_display);
        fps = initial.targetFps;
        MaterialButton fpsButton = action(R.string.settings_fps);
        updateFpsLabel(fpsButton);
        fpsButton.setOnClickListener(view -> new MaterialAlertDialogBuilder(context)
                .setTitle(R.string.settings_fps)
                .setSingleChoiceItems(new String[]{"30 FPS", "60 FPS", "90 FPS"},
                        fps == 90 ? 2 : fps == 60 ? 1 : 0, (dialog, index) -> {
                            fps = FPS_VALUES[index];
                            updateFpsLabel(fpsButton);
                            publish();
                            dialog.dismiss();
                        })
                .setNegativeButton(android.R.string.cancel, null).show());
        fastColor = toggle(R.string.settings_16bit, initial.fastColor);
        buttonOpacity = slider(R.string.settings_button_opacity, Math.round(initial.buttonOpacity * 100),
                Math.round(ViewerSettings.MIN_BUTTON_OPACITY * 100), 100, this::percent);
        buttonOpacity.setStepSize(1f);

        section(R.string.settings_input);
        directTouch = toggle(R.string.settings_direct_touch, initial.directTouch);
        immersiveMouse = toggle(R.string.settings_capture, initial.immersiveMouse);
        mouseSpeed = slider(R.string.settings_mouse_speed, initial.mouseSpeed, 4f);
        mouseWheelSpeed = slider(R.string.settings_scroll_speed, initial.mouseWheelSpeed, 5f);
        touchScrollSpeed = slider(R.string.settings_touch_scroll_speed, initial.touchScrollSpeed,
                ViewerSettings.MIN_TOUCH_SCROLL_SPEED, ViewerSettings.MAX_TOUCH_SCROLL_SPEED,
                v -> context.getString(R.string.settings_multiplier, v));
        cursorScale = slider(R.string.settings_cursor_scale, initial.cursorScale, 2f);
        accessibilityButton = action(R.string.settings_accessibility);
        accessibilityButton.setOnClickListener(view -> accessibility.run());

        section(R.string.settings_diagnostics);
        action(R.string.settings_external_test).setOnClickListener(view -> externalTest.run());
        action(R.string.feedback_title).setOnClickListener(view -> feedback.run());
    }

    void setAccessibilityStatus(boolean enabled) {
        accessibilityButton.setText(enabled ? R.string.settings_accessibility_on : R.string.settings_accessibility_off);
    }

    private void updateFpsLabel(MaterialButton button) {
        button.setText(getContext().getText(R.string.settings_fps) + " · "
                + getContext().getString(R.string.settings_fps_value, fps));
    }

    private void section(int title) {
        Context context = getContext();
        android.widget.TextView text = Ui.text(context, context.getText(title),
                com.google.android.material.R.style.TextAppearance_Material3_TitleMedium);
        text.setTextColor(Ui.color(context, androidx.appcompat.R.attr.colorPrimary));
        LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(-1, -2);
        params.topMargin = Ui.dp(context, 16);
        params.bottomMargin = Ui.dp(context, 4);
        settings.addView(text, params);
    }

    private MaterialSwitch toggle(int label, boolean value) {
        MaterialSwitch control = new MaterialSwitch(getContext());
        control.setText(label);
        control.setChecked(value);
        control.setMinHeight(Ui.dp(getContext(), 48));
        control.setOnCheckedChangeListener((view, checked) -> publish());
        settings.addView(control);
        return control;
    }

    private Slider slider(int label, float value, float max) {
        return slider(label, value, .5f, max, v -> percent(v * 100));
    }

    private Slider slider(int label, float value, float min, float max, LabelFormatter formatter) {
        Context context = getContext();
        android.widget.TextView title = Ui.text(context, "", com.google.android.material.R.style.TextAppearance_Material3_BodyMedium);
        Slider slider = new Slider(context);
        slider.setValueFrom(min);
        slider.setValueTo(max);
        slider.setValue(value);
        slider.setContentDescription(context.getText(label));
        slider.setLabelFormatter(formatter);
        title.setText(context.getText(label) + " · " + formatter.getFormattedValue(value));
        slider.addOnChangeListener((view, next, fromUser) -> {
            title.setText(context.getText(label) + " · " + formatter.getFormattedValue(next));
            if (fromUser) publish();
        });
        settings.addView(title);
        settings.addView(slider);
        return slider;
    }

    private String percent(float value) {
        return getContext().getString(R.string.settings_percent, Math.round(value));
    }

    private MaterialButton action(int title) {
        MaterialButton button = new MaterialButton(getContext(), null,
                com.google.android.material.R.attr.materialButtonOutlinedStyle);
        button.setText(title);
        settings.addView(button, new LinearLayout.LayoutParams(-1, -2));
        return button;
    }

    private void publish() {
        onChanged.accept(new ViewerSettings(directTouch.isChecked(), immersiveMouse.isChecked(),
                fastColor.isChecked(), fps, cursorScale.getValue(), mouseSpeed.getValue(),
                mouseWheelSpeed.getValue(), touchScrollSpeed.getValue(), buttonOpacity.getValue() / 100f));
    }
}
