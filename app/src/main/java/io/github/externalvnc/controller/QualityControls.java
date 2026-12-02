package io.github.externalvnc.controller;

import android.content.Context;
import android.widget.LinearLayout;
import android.widget.TextView;
import com.google.android.material.button.MaterialButton;
import com.google.android.material.dialog.MaterialAlertDialogBuilder;
import com.google.android.material.materialswitch.MaterialSwitch;
import java.util.Arrays;
import java.util.function.Consumer;
import java.util.function.IntConsumer;
import io.github.externalvnc.R;
import io.github.externalvnc.common.FrameRate;
import io.github.externalvnc.common.QualityMode;
import io.github.externalvnc.common.QualitySettings;

/** The same explicit quality choices are available on the settings page and in the viewer. */
final class QualityControls extends LinearLayout {
    private static final QualityMode[] MODES = QualityMode.values();
    private static final int[] MODE_LABELS = {R.string.quality_auto, R.string.quality_high,
            R.string.quality_balanced, R.string.quality_weak};
    private static final int[] MODE_HINTS = {R.string.quality_auto_hint, R.string.quality_high_hint,
            R.string.quality_balanced_hint, R.string.quality_weak_hint};
    private static final int[] COLORS = {R.string.quality_color_mode, R.string.quality_color_565,
            R.string.quality_color_888};

    private final Consumer<QualitySettings> changed;
    private final MaterialButton mode, fixed, maximum, color;
    private final TextView hint;
    private QualitySettings value;

    QualityControls(Context context, QualitySettings initial, Consumer<QualitySettings> changed) {
        super(context);
        setOrientation(VERTICAL);
        this.changed = changed;
        value = initial;
        mode = action();
        hint = Ui.text(context, "", com.google.android.material.R.style.TextAppearance_Material3_BodyMedium);
        addView(hint, new LayoutParams(-1, -2));
        fixed = action();
        maximum = action();
        color = action();
        MaterialSwitch retry = new MaterialSwitch(context);
        retry.setText(R.string.quality_auto_retry);
        retry.setChecked(value.autoReconnect());
        retry.setMinHeight(Ui.dp(context, 48));
        addView(retry, new LayoutParams(-1, -2));

        mode.setOnClickListener(v -> choose(R.string.quality_title, labels(MODE_LABELS), value.mode().ordinal(),
                index -> set(new QualitySettings(MODES[index], value.fixedFps(), 0, value.color(),
                        value.autoReconnect()))));
        fixed.setOnClickListener(v -> chooseRates(false));
        maximum.setOnClickListener(v -> chooseRates(true));
        color.setOnClickListener(v -> choose(R.string.quality_color_title, labels(COLORS), value.color().ordinal(),
                index -> set(new QualitySettings(value.mode(), value.fixedFps(), value.maximumFps(),
                        QualitySettings.Color.values()[index], value.autoReconnect()))));
        retry.setOnCheckedChangeListener((button, enabled) -> set(new QualitySettings(value.mode(),
                value.fixedFps(), value.maximumFps(), value.color(), enabled)));
        updateLabels();
    }

    static int modeLabel(QualityMode mode) { return MODE_LABELS[mode.ordinal()]; }

    private MaterialButton action() {
        MaterialButton button = new MaterialButton(getContext(), null,
                com.google.android.material.R.attr.materialButtonOutlinedStyle);
        button.setAllCaps(false);
        addView(button, new LayoutParams(-1, -2));
        return button;
    }

    private void chooseRates(boolean cap) {
        int[] supported = Arrays.stream(FrameRate.values()).filter(fps -> !cap ||
                (fps >= value.mode().minimumFps && fps <= value.mode().maximumFps)).toArray();
        String[] entries = new String[supported.length + 1];
        Context context = getContext();
        entries[0] = context.getString(cap ? R.string.quality_default_cap : R.string.quality_adaptive);
        int checked = 0;
        for (int i = 0; i < supported.length; i++) {
            int fps = supported[i];
            entries[i + 1] = context.getString(fps == 90 ? R.string.quality_advanced_fps
                    : R.string.settings_fps_value, fps);
            if (fps == (cap ? value.maximumFps() : value.fixedFps())) checked = i + 1;
        }
        choose(cap ? R.string.settings_fps : R.string.quality_fixed_title, entries, checked, index -> {
            int selected = index == 0 ? 0 : supported[index - 1];
            set(new QualitySettings(value.mode(), cap ? value.fixedFps() : selected,
                    cap ? selected : value.maximumFps(), value.color(), value.autoReconnect()));
        });
    }

    private String[] labels(int[] resources) {
        return Arrays.stream(resources).mapToObj(getContext()::getString).toArray(String[]::new);
    }

    private void choose(int title, String[] entries, int checked, IntConsumer selected) {
        new MaterialAlertDialogBuilder(getContext()).setTitle(title)
                .setSingleChoiceItems(entries, checked, (dialog, index) -> {
                    selected.accept(index);
                    dialog.dismiss();
                }).setNegativeButton(android.R.string.cancel, null).show();
    }

    private void set(QualitySettings next) {
        if (next.equals(value)) return;
        value = next;
        updateLabels();
        changed.accept(value);
    }

    private void updateLabels() {
        Context context = getContext();
        mode.setText(modeLabel(value.mode()));
        hint.setText(MODE_HINTS[value.mode().ordinal()]);
        fixed.setText(value.fixedFps() == 0 ? context.getString(R.string.quality_adaptive)
                : context.getString(R.string.quality_fixed_value, value.fixedFps()));
        maximum.setEnabled(value.fixedFps() == 0);
        maximum.setText(context.getString(R.string.quality_cap_value, value.cap()));
        color.setText(context.getString(R.string.quality_color_value, context.getString(COLORS[value.color().ordinal()])));
    }
}
