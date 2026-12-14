package io.github.externalvnc.controller;

import android.content.Context;
import android.widget.LinearLayout;

import com.google.android.material.materialswitch.MaterialSwitch;

import io.github.externalvnc.R;
import io.github.externalvnc.app.VncApplication;

/** Displays the persisted next-transport preference without replacing a live producer. */
final class VulkanOutputControls extends LinearLayout {
    VulkanOutputControls(Context context, VncApplication application) {
        super(context);
        setOrientation(VERTICAL);
        MaterialSwitch vulkan = control(R.string.vulkan_experimental_title, application.experimentalVulkan());
        hint(R.string.vulkan_experimental_hint);
        MaterialSwitch unified = control(R.string.vulkan_unified_title, application.unifiedVulkan());
        hint(R.string.vulkan_unified_hint);
        unified.setEnabled(vulkan.isChecked());
        vulkan.setOnCheckedChangeListener((view, checked) -> {
            unified.setEnabled(checked);
            application.setExperimentalVulkan(checked);
        });
        unified.setOnCheckedChangeListener((view, checked) -> application.setUnifiedVulkan(checked));
    }

    private MaterialSwitch control(int label, boolean value) {
        var control = new MaterialSwitch(getContext());
        control.setText(label);
        control.setChecked(value);
        control.setMinHeight(Ui.dp(getContext(), 48));
        addView(control);
        return control;
    }

    private void hint(int label) {
        Context context = getContext();
        addView(Ui.text(context, context.getText(label),
                com.google.android.material.R.style.TextAppearance_Material3_BodySmall));
    }
}
