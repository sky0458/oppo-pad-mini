package io.github.externalvnc.controller;

import android.content.Context;
import android.widget.LinearLayout;
import android.widget.ScrollView;

import com.google.android.material.button.MaterialButton;
import com.google.android.material.materialswitch.MaterialSwitch;
import com.google.android.material.slider.LabelFormatter;
import com.google.android.material.slider.Slider;

import java.util.function.Consumer;

import io.github.externalvnc.R;
import io.github.externalvnc.common.EncodingMode;
import io.github.externalvnc.common.KeyboardAppearance;
import io.github.externalvnc.common.TrafficControlPreferences;
import io.github.externalvnc.common.ViewerSettings;
import io.github.externalvnc.common.QualitySettings;

final class SettingsPanel extends ScrollView {
    private final LinearLayout settings;
    private final Consumer<ViewerSettings> onChanged;
    private final MaterialSwitch directTouch, immersiveMouse;
    private final Slider cursorScale, buttonOpacity;
    private final InputControls inputControls;
    private final Slider keyboardOpacity, keyboardScale;
    private final MaterialButton accessibilityButton;
    private QualitySettings quality;
    private EncodingMode encodingMode;
    private TrafficControlPreferences trafficControl;

    SettingsPanel(Context context, ViewerSettings initial, Consumer<ViewerSettings> changed,
                  Runnable accessibility, Runnable externalTest, Runnable feedback, Runnable about) {
        super(context);
        onChanged = changed;
        settings = Ui.column(context);
        int padding = Ui.dp(context, 20);
        settings.setPadding(padding, 0, padding, padding);
        addView(settings, new LayoutParams(-1, -2));

        quality = initial.quality;
        encodingMode = initial.encodingMode;
        trafficControl = initial.trafficControl == null
                ? TrafficControlPreferences.defaults() : initial.trafficControl;
        section(R.string.quality_title);
        settings.addView(new QualityControls(context, quality, encodingMode, trafficControl,
                value -> {
                    quality = value;
                    publish();
                },
                enc -> {
                    encodingMode = enc;
                    publish();
                },
                tc -> {
                    trafficControl = tc;
                    publish();
                },
                null));
        section(R.string.settings_display);
        buttonOpacity = percentSlider(R.string.settings_button_opacity, initial.buttonOpacity,
                ViewerSettings.MIN_BUTTON_OPACITY);

        section(R.string.settings_input);
        directTouch = toggle(R.string.settings_direct_touch, initial.directTouch);
        immersiveMouse = toggle(R.string.settings_capture, initial.immersiveMouse);
        inputControls = new InputControls(context, initial.input, ignored -> publish());
        settings.addView(inputControls);
        cursorScale = slider(R.string.settings_cursor_scale, initial.cursorScale, 2f);
        keyboardOpacity = percentSlider(R.string.settings_keyboard_opacity, initial.keyboard.opacity(),
                KeyboardAppearance.MIN_OPACITY);
        keyboardScale = percentSlider(R.string.settings_keyboard_size, initial.keyboard.scale(),
                KeyboardAppearance.MIN_SCALE);
        accessibilityButton = action(R.string.settings_accessibility);
        accessibilityButton.setOnClickListener(view -> accessibility.run());

        section(R.string.settings_diagnostics);
        action(R.string.settings_external_test).setOnClickListener(view -> externalTest.run());
        action(R.string.feedback_title).setOnClickListener(view -> feedback.run());
        action(R.string.about_app).setOnClickListener(view -> about.run());
    }

    void setAccessibilityStatus(boolean enabled) {
        accessibilityButton.setText(enabled ? R.string.settings_accessibility_on : R.string.settings_accessibility_off);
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

    private Slider percentSlider(int label, float value, float min) {
        Slider control = slider(label, Math.round(value * 100), Math.round(min * 100), 100, this::percent);
        control.setStepSize(1f);
        return control;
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
        title.setText(context.getString(R.string.settings_slider_value, context.getText(label),
                formatter.getFormattedValue(value)));
        slider.addOnChangeListener((view, next, fromUser) -> {
            title.setText(context.getString(R.string.settings_slider_value, context.getText(label),
                    formatter.getFormattedValue(next)));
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
                quality, encodingMode, trafficControl, cursorScale.getValue(), buttonOpacity.getValue() / 100f,
                new KeyboardAppearance(keyboardOpacity.getValue() / 100f, keyboardScale.getValue() / 100f),
                inputControls.settings()));
    }
}
