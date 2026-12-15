package io.github.externalvnc.controller;

import android.content.Context;
import android.widget.LinearLayout;
import com.google.android.material.materialswitch.MaterialSwitch;
import io.github.externalvnc.R;
import io.github.externalvnc.app.VncApplication;
import io.github.externalvnc.common.EfficiencyStatus;

final class EfficiencyControls extends LinearLayout {
    EfficiencyControls(Context context, VncApplication app) {
        super(context);
        setOrientation(VERTICAL);
        var toggle = new MaterialSwitch(context);
        toggle.setText(R.string.efficiency_protection_title);
        toggle.setMinHeight(Ui.dp(context, 48));
        toggle.setChecked(app.thermalProtection());
        toggle.setOnCheckedChangeListener((button, checked) -> app.changeThermalProtection(checked));
        addView(toggle);
        addView(Ui.text(context, context.getText(R.string.efficiency_protection_help),
                com.google.android.material.R.style.TextAppearance_Material3_BodySmall));
    }

    static void append(Context context, StringBuilder text, EfficiencyStatus status) {
        int label = switch (status.mode()) {
            case HOT -> R.string.efficiency_state_hot;
            case COOLING -> R.string.efficiency_state_cooling;
            case READY -> R.string.efficiency_state_ready;
            case UNAVAILABLE -> R.string.efficiency_state_unavailable;
            case MONITOR_ONLY -> status.thermal() == EfficiencyStatus.Thermal.SEVERE
                    ? R.string.efficiency_state_monitor_hot : 0;
        };
        if (label != 0) text.append('\n').append(context.getText(label));
    }
}
