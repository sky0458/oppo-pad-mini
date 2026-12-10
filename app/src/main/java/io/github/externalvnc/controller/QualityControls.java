package io.github.externalvnc.controller;

import android.content.Context;
import android.text.InputType;
import android.view.View;
import android.widget.EditText;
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
import io.github.externalvnc.common.TrafficControlPreferences;
import io.github.externalvnc.common.TrafficExperiment;

/** The same explicit quality, encoding, and collapsible advanced traffic choices are available on the settings page and in the viewer. */
final class QualityControls extends LinearLayout {
    private static final QualityMode[] MODES = QualityMode.values();
    private static final EncodingMode[] ENCODING_MODES = EncodingMode.values();
    private static final double[] SOFT_BUDGET_PRESETS = {0.0, 5.0, 10.0, 20.0};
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
    private final Consumer<TrafficControlPreferences> trafficChanged;
    private final MaterialButton mode, fixed, maximum, color, encoding, reconnectButton;
    private final MaterialButton advancedTrafficToggle, softBudgetButton;
    private final MaterialButton requestFixed, requestMaximum;
    private final LinearLayout advancedTrafficPanel;
    private final TextView hint, encodingHint, encodingPending;
    private QualitySettings value;
    private EncodingMode encodingMode;
    private TrafficControlPreferences trafficPrefs;
    private final EncodingMode initialEncodingMode;
    private boolean advancedTrafficExpanded;

    QualityControls(Context context, QualitySettings initial, EncodingMode initialEncoding,
                    Consumer<QualitySettings> changed, Consumer<EncodingMode> encodingChanged,
                    Runnable reconnectNow) {
        this(context, initial, initialEncoding, TrafficControlPreferences.defaults(),
                changed, encodingChanged, null, reconnectNow);
    }

    QualityControls(Context context, QualitySettings initial, EncodingMode initialEncoding,
                    TrafficControlPreferences initialTraffic,
                    Consumer<QualitySettings> changed, Consumer<EncodingMode> encodingChanged,
                    Consumer<TrafficControlPreferences> trafficChanged,
                    Runnable reconnectNow) {
        super(context);
        setOrientation(VERTICAL);
        this.changed = changed;
        this.encodingChanged = encodingChanged;
        this.trafficChanged = trafficChanged;
        value = initial;
        encodingMode = initialEncoding == null ? EncodingMode.AUTO : initialEncoding;
        trafficPrefs = initialTraffic == null ? TrafficControlPreferences.defaults() : initialTraffic;
        initialEncodingMode = encodingMode;

        mode = action(this);
        hint = Ui.text(context, "", com.google.android.material.R.style.TextAppearance_Material3_BodyMedium);
        addView(hint, new LayoutParams(-1, -2));
        fixed = action(this);
        maximum = action(this);
        color = action(this);
        encoding = action(this);
        encodingHint = Ui.text(context, "", com.google.android.material.R.style.TextAppearance_Material3_BodyMedium);
        addView(encodingHint, new LayoutParams(-1, -2));

        encodingPending = Ui.text(context, context.getText(R.string.encoding_pending),
                com.google.android.material.R.style.TextAppearance_Material3_BodySmall);
        encodingPending.setVisibility(View.GONE);
        addView(encodingPending, new LayoutParams(-1, -2));

        if (reconnectNow != null) {
            reconnectButton = action(this);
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

        // Default-collapsed "Advanced Traffic Control" section (FR-09, FR-14).
        advancedTrafficToggle = action(this);
        advancedTrafficPanel = new LinearLayout(context);
        advancedTrafficPanel.setOrientation(VERTICAL);
        advancedTrafficPanel.setVisibility(View.GONE);
        int indent = Ui.dp(context, 8);
        advancedTrafficPanel.setPadding(indent, Ui.dp(context, 4), 0, Ui.dp(context, 4));
        addView(advancedTrafficPanel, new LayoutParams(-1, -2));

        requestFixed = action(advancedTrafficPanel);
        requestMaximum = action(advancedTrafficPanel);

        MaterialSwitch autoEncodingSwitch = trafficSwitch(context, R.string.traffic_pref_auto_encoding,
                trafficPrefs.autoEncoding(), TrafficExperiment.AUTOMATIC_ENCODING.available(), checked -> setTraffic(trafficPrefs.withAutoEncoding(checked)));
        advancedTrafficPanel.addView(autoEncodingSwitch, new LayoutParams(-1, -2));

        MaterialSwitch weakSingleDisplaySwitch = trafficSwitch(context, R.string.traffic_pref_weak_single_display,
                trafficPrefs.weakNetSingleDisplay(), TrafficExperiment.AUTOMATIC_DISPLAY.available(), checked -> setTraffic(trafficPrefs.withWeakNetSingleDisplay(checked)));
        advancedTrafficPanel.addView(weakSingleDisplaySwitch, new LayoutParams(-1, -2));
        advancedTrafficPanel.addView(trafficSwitch(context, R.string.traffic_pref_smaller_display_advice,
                trafficPrefs.recommendSmallerDisplay(), true,
                checked -> setTraffic(trafficPrefs.withRecommendSmallerDisplay(checked))), new LayoutParams(-1, -2));

        softBudgetButton = action(advancedTrafficPanel);
        softBudgetButton.setOnClickListener(v -> chooseSoftBudget());

        MaterialSwitch experimentalPushSwitch = trafficSwitch(context, R.string.traffic_pref_experimental_push,
                trafficPrefs.experimentalApplePushControl(), appleExperimentAvailable(),
                checked -> setTraffic(trafficPrefs.withExperimentalApplePushControl(checked)));
        advancedTrafficPanel.addView(experimentalPushSwitch, new LayoutParams(-1, -2));

        MaterialSwitch experimentalEncodingSwitch = trafficSwitch(context,
                R.string.traffic_pref_experimental_encoding_switch,
                trafficPrefs.experimentalRuntimeEncodingSwitch(), TrafficExperiment.RUNTIME_ENCODING.available(),
                checked -> setTraffic(trafficPrefs.withExperimentalRuntimeEncodingSwitch(checked)));
        advancedTrafficPanel.addView(experimentalEncodingSwitch, new LayoutParams(-1, -2));

        TextView expHint = Ui.text(context, context.getText(R.string.traffic_experiment_unavailable),
                com.google.android.material.R.style.TextAppearance_Material3_BodySmall);
        advancedTrafficPanel.addView(expHint, new LayoutParams(-1, -2));
        advancedTrafficPanel.addView(Ui.text(context, context.getText(R.string.traffic_remote_resolution_unverified),
                com.google.android.material.R.style.TextAppearance_Material3_BodySmall), new LayoutParams(-1, -2));

        advancedTrafficToggle.setOnClickListener(v -> {
            advancedTrafficExpanded = !advancedTrafficExpanded;
            advancedTrafficPanel.setVisibility(advancedTrafficExpanded ? View.VISIBLE : View.GONE);
            updateLabels();
        });

        bindQualityActions(retry);
        updateLabels();
    }

    private void bindQualityActions(MaterialSwitch retry) {
        mode.setOnClickListener(v -> choose(R.string.quality_title, labels(MODE_LABELS), value.mode().ordinal(),
                index -> set(value.withMode(MODES[index]))));
        fixed.setOnClickListener(v -> chooseRates(false, false));
        maximum.setOnClickListener(v -> chooseRates(true, false));
        requestFixed.setOnClickListener(v -> chooseRates(false, true));
        requestMaximum.setOnClickListener(v -> chooseRates(true, true));
        color.setOnClickListener(v -> choose(R.string.quality_color_title, labels(COLORS), value.color().ordinal(),
                index -> set(value.withColor(QualitySettings.Color.values()[index]))));
        encoding.setOnClickListener(v -> choose(R.string.encoding_title, labels(ENCODING_LABELS), encodingMode.ordinal(),
                index -> setEncoding(ENCODING_MODES[index])));
        retry.setOnCheckedChangeListener((button, enabled) -> set(value.withAutoReconnect(enabled)));
    }

    static int modeLabel(QualityMode mode) { return MODE_LABELS[mode.ordinal()]; }
    static int encodingLabel(EncodingMode mode) {
        return ENCODING_LABELS[(mode == null ? EncodingMode.AUTO : mode).ordinal()];
    }

    private MaterialButton action(LinearLayout container) {
        MaterialButton button = new MaterialButton(getContext(), null,
                com.google.android.material.R.attr.materialButtonOutlinedStyle);
        button.setAllCaps(false);
        container.addView(button, new LayoutParams(-1, -2));
        return button;
    }

    static CharSequence applePushLabel(Context context, io.github.externalvnc.common.TrafficControlMode.ApplePushStatus push) {
        return switch (push.phase()) {
            case REQUESTED, WAITING_SEND, SENDING -> context.getText(R.string.traffic_sidebar_apple_push_waiting_send);
            case CANCEL_PENDING, ROLLING_BACK, ROLLBACK_SENDING ->
                    context.getText(R.string.traffic_sidebar_apple_push_rolling_back);
            case ROLLBACK_UNCONFIRMED -> context.getText(R.string.traffic_sidebar_apple_push_unconfirmed);
            case SEND_OUTCOME_UNKNOWN -> context.getText(R.string.apple_push_send_uncertain);
            case WAITING_VERIFY -> context.getText(R.string.traffic_sidebar_apple_push_verifying);
            case INCONCLUSIVE -> context.getText(R.string.traffic_sidebar_apple_push_inconclusive);
            case UNSUPPORTED, FAILED -> context.getText(R.string.traffic_sidebar_apple_push_unsupported);
            case EFFECTIVE -> effectiveApplePushLabel(context, push);
            default -> context.getText(R.string.traffic_sidebar_apple_push_default);
        };
    }

    private static CharSequence effectiveApplePushLabel(Context context, io.github.externalvnc.common.TrafficControlMode.ApplePushStatus push) {
        if (push.isEffectiveAppleControl()) {
            if (push.mode() == io.github.externalvnc.common.TrafficControlMode.PushMode.THROTTLED_PUSH) {
                return context.getString(R.string.traffic_sidebar_apple_push_throttled, push.intervalMs());
            }
            if (push.mode() == io.github.externalvnc.common.TrafficControlMode.PushMode.REQUEST_PACED) {
                return context.getText(R.string.traffic_sidebar_apple_push_request_paced);
            }
        }
        return context.getText(R.string.traffic_sidebar_apple_push_default);
    }

    private static boolean appleExperimentAvailable() {
        return TrafficExperiment.APPLE_INTERVAL.available() || TrafficExperiment.APPLE_REQUEST_PACING.available()
                || TrafficExperiment.APPLE_REGION.available();
    }

    private static MaterialSwitch trafficSwitch(Context context, int labelRes, boolean checked, boolean enabled,
                                                Consumer<Boolean> onToggle) {
        MaterialSwitch sw = new MaterialSwitch(context);
        sw.setText(labelRes);
        sw.setChecked(checked);
        sw.setEnabled(enabled);
        sw.setMinHeight(Ui.dp(context, 48));
        sw.setOnCheckedChangeListener((button, isChecked) -> onToggle.accept(isChecked));
        return sw;
    }

    private void chooseSoftBudget() {
        Context context = getContext();
        String[] entries = new String[]{
                context.getString(R.string.traffic_pref_soft_budget_unlimited),
                context.getString(R.string.traffic_pref_soft_budget_mb_min, 5.0),
                context.getString(R.string.traffic_pref_soft_budget_mb_min, 10.0),
                context.getString(R.string.traffic_pref_soft_budget_mb_min, 20.0),
                context.getString(R.string.traffic_pref_soft_budget_custom)
        };
        int checked = 4;
        double current = trafficPrefs.softBudgetMbPerMin();
        for (int i = 0; i < SOFT_BUDGET_PRESETS.length; i++) {
            if (Math.abs(current - SOFT_BUDGET_PRESETS[i]) < 0.01) {
                checked = i;
                break;
            }
        }
        choose(R.string.traffic_pref_soft_budget_title, entries, checked, index -> {
            if (index < SOFT_BUDGET_PRESETS.length) {
                setTraffic(trafficPrefs.withSoftBudgetMbPerMin(SOFT_BUDGET_PRESETS[index]));
            } else {
                promptCustomSoftBudget();
            }
        });
    }

    private void promptCustomSoftBudget() {
        Context context = getContext();
        EditText input = new EditText(context);
        input.setInputType(InputType.TYPE_CLASS_NUMBER);
        input.setHint(R.string.traffic_pref_soft_budget_custom_hint);
        if (trafficPrefs.hasSoftBudget()) {
            input.setText(String.valueOf(Math.round(trafficPrefs.softBudgetMbPerMin())));
        }
        new MaterialAlertDialogBuilder(context)
                .setTitle(R.string.traffic_pref_soft_budget_title)
                .setView(input)
                .setPositiveButton(android.R.string.ok, (d, which) -> {
                    try {
                        double parsed = Double.parseDouble(input.getText().toString().trim());
                        setTraffic(trafficPrefs.withSoftBudgetMbPerMin(parsed));
                    } catch (NumberFormatException ignored) { }
                })
                .setNegativeButton(android.R.string.cancel, null)
                .show();
    }

    private void chooseRates(boolean cap, boolean request) {
        int[] supported = Arrays.stream(FrameRate.values()).filter(fps -> !cap ||
                (fps >= value.mode().minimumFps && fps <= value.mode().maximumFps)).toArray();
        QualitySettings rates = request ? value.requestPolicy() : value;
        int selectedRate = cap ? rates.maximumFps() : rates.fixedFps();
        String[] entries = new String[supported.length + 1];
        Context context = getContext();
        entries[0] = context.getString(cap ? R.string.quality_default_cap : R.string.quality_adaptive);
        int checked = 0;
        for (int i = 0; i < supported.length; i++) {
            int fps = supported[i];
            entries[i + 1] = context.getString(fps == 90 ? R.string.quality_advanced_fps
                    : R.string.settings_fps_value, fps);
            if (fps == selectedRate) checked = i + 1;
        }
        int title = request ? R.string.quality_request_rate_title : R.string.quality_presentation_title;
        choose(title, entries, checked, index -> changeRate(rates, request, cap, index == 0 ? 0 : supported[index - 1]));
    }

    private void changeRate(QualitySettings rates, boolean request, boolean cap, int selected) {
        int chosenFixed = cap ? rates.fixedFps() : selected;
        int chosenMaximum = cap ? selected : rates.maximumFps();
        set(request ? value.withRequestRate(chosenFixed, chosenMaximum)
                : value.withPresentationRate(chosenFixed, chosenMaximum));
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

    private void setTraffic(TrafficControlPreferences next) {
        if (next.equals(trafficPrefs)) return;
        trafficPrefs = next;
        updateLabels();
        if (trafficChanged != null) trafficChanged.accept(trafficPrefs);
    }

    private void updateLabels() {
        Context context = getContext();
        mode.setText(modeLabel(value.mode()));
        hint.setText(MODE_HINTS[value.mode().ordinal()]);
        labelRates(fixed, maximum, value, R.string.quality_presentation_title);
        labelRates(requestFixed, requestMaximum, value.requestPolicy(), R.string.quality_request_rate_title);
        color.setText(context.getString(R.string.quality_color_value, context.getString(COLORS[value.color().ordinal()])));
        encoding.setText(context.getString(R.string.encoding_value, context.getString(encodingLabel(encodingMode))));
        encodingHint.setText(ENCODING_HINTS[encodingMode.ordinal()]);
        boolean pending = reconnectButton != null && encodingMode != initialEncodingMode;
        encodingPending.setVisibility(pending ? View.VISIBLE : View.GONE);
        if (reconnectButton != null) reconnectButton.setVisibility(pending ? View.VISIBLE : View.GONE);
        advancedTrafficToggle.setText(advancedTrafficExpanded
                ? R.string.traffic_advanced_toggle_expanded : R.string.traffic_advanced_toggle_collapsed);
        String budgetText = trafficPrefs.hasSoftBudget()
                ? context.getString(R.string.traffic_pref_soft_budget_mb_min, trafficPrefs.softBudgetMbPerMin())
                : context.getString(R.string.traffic_pref_soft_budget_unlimited);
        softBudgetButton.setText(context.getString(R.string.traffic_pref_soft_budget_label, budgetText));
    }

    private void labelRates(MaterialButton fixed, MaterialButton maximum, QualitySettings rates, int title) {
        Context context = getContext();
        String name = context.getString(title);
        String selected = rates.fixedFps() == 0 ? context.getString(R.string.quality_adaptive)
                : context.getString(R.string.quality_fixed_value, rates.fixedFps());
        fixed.setText(context.getString(R.string.settings_slider_value, name, selected));
        maximum.setEnabled(rates.fixedFps() == 0);
        maximum.setText(context.getString(R.string.settings_slider_value, name,
                context.getString(R.string.quality_cap_value, rates.cap())));
    }
}
