package io.github.externalvnc.controller;

import android.content.Context;
import android.view.View;
import android.widget.LinearLayout;
import android.widget.TextView;
import com.google.android.material.button.MaterialButton;
import com.google.android.material.dialog.MaterialAlertDialogBuilder;
import com.google.android.material.materialswitch.MaterialSwitch;
import java.util.Arrays;
import java.util.function.Consumer;
import java.util.function.IntConsumer;
import io.github.externalvnc.R;
import io.github.externalvnc.common.EncodingMode;
import io.github.externalvnc.common.FrameRate;
import io.github.externalvnc.common.QualityMode;
import io.github.externalvnc.common.QualitySettings;

/** The same explicit quality and encoding choices are available on the settings page and in the viewer. */
final class QualityControls extends LinearLayout {
    private static final QualityMode[] MODES = QualityMode.values();
    private static final EncodingMode[] ENCODING_MODES = EncodingMode.values();
    private static final int[] MODE_LABELS = {R.string.quality_auto, R.string.quality_high,
            R.string.quality_balanced, R.string.quality_weak};
    private static final int[] MODE_HINTS = {R.string.quality_auto_hint, R.string.quality_high_hint,
            R.string.quality_balanced_hint, R.string.quality_weak_hint};
    private static final int[] ENCODING_LABELS = {R.string.encoding_auto, R.string.encoding_compatible,
            R.string.encoding_zrle, R.string.encoding_ard_thousands, R.string.encoding_ard_mvs};
    private static final int[] ENCODING_HINTS = {R.string.encoding_auto_hint, R.string.encoding_compatible_hint,
            R.string.encoding_zrle_hint, R.string.encoding_ard_thousands_hint, R.string.encoding_ard_mvs_hint};
    private static final int[] COLORS = {R.string.quality_color_mode, R.string.quality_color_565,
            R.string.quality_color_888};

    private final Consumer<QualitySettings> changed;
    private final Consumer<EncodingMode> encodingChanged;
    private final MaterialButton mode, fixed, maximum, color, encoding, reconnectButton;
    private final TextView hint, encodingHint, encodingPending;
    private QualitySettings value;
    private EncodingMode encodingMode;
    private final EncodingMode initialEncodingMode;

    QualityControls(Context context, QualitySettings initial, EncodingMode initialEncoding,
                    Consumer<QualitySettings> changed, Consumer<EncodingMode> encodingChanged,
                    Runnable reconnectNow) {
        super(context);
        setOrientation(VERTICAL);
        this.changed = changed;
        this.encodingChanged = encodingChanged;
        value = initial;
        encodingMode = initialEncoding == null ? EncodingMode.AUTO : initialEncoding;
        initialEncodingMode = encodingMode;

        mode = action();
        hint = Ui.text(context, "", com.google.android.material.R.style.TextAppearance_Material3_BodyMedium);
        addView(hint, new LayoutParams(-1, -2));
        fixed = action();
        maximum = action();
        color = action();
        encoding = action();
        encodingHint = Ui.text(context, "", com.google.android.material.R.style.TextAppearance_Material3_BodyMedium);
        addView(encodingHint, new LayoutParams(-1, -2));

        encodingPending = Ui.text(context, context.getText(R.string.encoding_pending),
                com.google.android.material.R.style.TextAppearance_Material3_BodySmall);
        encodingPending.setVisibility(View.GONE);
        addView(encodingPending, new LayoutParams(-1, -2));

        if (reconnectNow != null) {
            reconnectButton = action();
            reconnectButton.setText(R.string.encoding_reconnect_now);
            reconnectButton.setVisibility(View.GONE);
            reconnectButton.setOnClickListener(v -> reconnectNow.run());
        } else {
            reconnectButton = null;
        }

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
        encoding.setOnClickListener(v -> choose(R.string.encoding_title, labels(ENCODING_LABELS), encodingMode.ordinal(),
                index -> setEncoding(ENCODING_MODES[index])));
        retry.setOnCheckedChangeListener((button, enabled) -> set(new QualitySettings(value.mode(),
                value.fixedFps(), value.maximumFps(), value.color(), enabled)));
        updateLabels();
    }

    static int modeLabel(QualityMode mode) { return MODE_LABELS[mode.ordinal()]; }
    static int encodingLabel(EncodingMode mode) {
        return ENCODING_LABELS[(mode == null ? EncodingMode.AUTO : mode).ordinal()];
    }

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

    private void setEncoding(EncodingMode next) {
        if (next == encodingMode) return;
        encodingMode = next;
        updateLabels();
        if (encodingChanged != null) encodingChanged.accept(encodingMode);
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
        encoding.setText(context.getString(R.string.encoding_value, context.getString(encodingLabel(encodingMode))));
        encodingHint.setText(ENCODING_HINTS[encodingMode.ordinal()]);
        boolean pending = reconnectButton != null && encodingMode != initialEncodingMode;
        encodingPending.setVisibility(pending ? View.VISIBLE : View.GONE);
        if (reconnectButton != null) reconnectButton.setVisibility(pending ? View.VISIBLE : View.GONE);
    }
}
