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
import io.github.externalvnc.common.RenderProfile;
import io.github.externalvnc.common.TouchMode;
import io.github.externalvnc.common.QualitySettings;

final class SettingsPanel extends ScrollView {
    private final LinearLayout settings;
    private final Consumer<ViewerSettings> onChanged;
    private final MaterialSwitch smooth, immersiveMouse, swapAltCommand;
    private TouchMode touchMode;
    private final Slider cursorScale, buttonOpacity;
    private final TrackpadControls trackpadControls;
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

        addPixelBackendSelector(context);
        smooth = toggle(R.string.smooth_surface, initial.renderProfile == RenderProfile.SMOOTH);
        hint(context, R.string.render_help);
        section(R.string.settings_input);
        touchMode = initial.touchMode;
        addTouchModes(context);
        hint(context, R.string.touch_help);
        trackpadControls = new TrackpadControls(context, initial.trackpad, ignored -> publish());
        settings.addView(trackpadControls);
        immersiveMouse = toggle(R.string.settings_capture, initial.immersiveMouse);
        inputControls = new InputControls(context, initial.input, ignored -> publish());
        settings.addView(inputControls);
        cursorScale = slider(R.string.settings_cursor_scale, initial.cursorScale, 0f, 2f, v -> percent(v * 100));
        keyboardOpacity = percentSlider(R.string.settings_keyboard_opacity, initial.keyboard.opacity(),
                KeyboardAppearance.MIN_OPACITY);
        keyboardScale = percentSlider(R.string.settings_keyboard_size, initial.keyboard.scale(),
                KeyboardAppearance.MIN_SCALE);
        swapAltCommand = toggle(R.string.tools_keyboard_swap_alt_command, initial.keyboard.swapAltCommand());
        accessibilityButton = action(R.string.settings_accessibility);
        accessibilityButton.setOnClickListener(view -> accessibility.run());

        section(R.string.settings_diagnostics);
        action(R.string.settings_external_test).setOnClickListener(view -> externalTest.run());
        action(R.string.feedback_title).setOnClickListener(view -> feedback.run());
        action(R.string.about_app).setOnClickListener(view -> about.run());
    }

    private void hint(Context context, int label) {
        settings.addView(Ui.text(context, context.getText(label),
                com.google.android.material.R.style.TextAppearance_Material3_BodySmall));
    }

    private void addTouchModes(Context context) {
        var group = new android.widget.RadioGroup(context);
        for (TouchMode mode : TouchMode.values()) {
            var button = new com.google.android.material.radiobutton.MaterialRadioButton(context);
            button.setId(android.view.View.generateViewId());
            button.setText(switch (mode) {
                case DIRECT -> R.string.direct_touch;
                case TOUCHPAD -> R.string.relative_touch;
                case APPLE_TRACKPAD -> R.string.apple_touch;
            });
            group.addView(button);
            if (mode == touchMode) group.check(button.getId());
            button.setOnClickListener(v -> {
                touchMode = mode;
                publish();
            });
        }
        settings.addView(group);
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

    private void addPixelBackendSelector(Context context) {
        if (!(context.getApplicationContext() instanceof io.github.externalvnc.app.VncApplication application)) return;
        section(R.string.pixel_backend_title);
        String[] policies = {"AUTO", "JAVA_REFERENCE", "NATIVE_REQUIRED"};
        android.widget.Spinner selector = new android.widget.Spinner(context);
        selector.setAdapter(new android.widget.ArrayAdapter<>(context, android.R.layout.simple_spinner_dropdown_item,
                new String[]{"AUTO", "JAVA_REFERENCE", "NATIVE_REQUIRED"}));
        selector.setSelection(java.util.Arrays.asList(policies).indexOf(application.pixelBackend()));
        selector.setOnItemSelectedListener(new android.widget.AdapterView.OnItemSelectedListener() {
            @Override public void onItemSelected(android.widget.AdapterView<?> parent, android.view.View view, int position, long id) {
                if (!policies[position].equals(application.pixelBackend())) application.setPixelBackend(policies[position]);
            }
            @Override public void onNothingSelected(android.widget.AdapterView<?> parent) { }
        });
        settings.addView(selector);
        addVulkanSelector(context, application);
    }

    private void addVulkanSelector(Context context, io.github.externalvnc.app.VncApplication application) {
        MaterialSwitch control = new MaterialSwitch(context);
        control.setText(R.string.vulkan_experimental_title);
        control.setChecked(application.experimentalVulkan());
        control.setMinHeight(Ui.dp(context, 48));
        settings.addView(control);
        control.setOnCheckedChangeListener((view, checked) -> application.setExperimentalVulkan(checked));
        settings.addView(Ui.text(context, context.getText(R.string.vulkan_experimental_hint),
                com.google.android.material.R.style.TextAppearance_Material3_BodySmall));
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
        onChanged.accept(new ViewerSettings(touchMode, smooth.isChecked() ? RenderProfile.SMOOTH : RenderProfile.ORIGINAL,
                immersiveMouse.isChecked(),
                quality, encodingMode, trafficControl, cursorScale.getValue(), buttonOpacity.getValue() / 100f,
                new KeyboardAppearance(keyboardOpacity.getValue() / 100f, keyboardScale.getValue() / 100f, swapAltCommand.isChecked()),
                inputControls.settings(), trackpadControls.settings()));
    }
}
