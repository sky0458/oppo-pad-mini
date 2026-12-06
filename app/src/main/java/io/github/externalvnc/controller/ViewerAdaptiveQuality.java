package io.github.externalvnc.controller;

import android.content.Context;
import android.view.View;
import android.widget.LinearLayout;
import android.widget.Toast;
import com.google.android.material.button.MaterialButton;
import com.google.android.material.dialog.MaterialAlertDialogBuilder;
import io.github.externalvnc.R;
import io.github.externalvnc.common.AdaptiveRateDecision;
import io.github.externalvnc.common.FramePerformance.Bottleneck;
import io.github.externalvnc.common.QualityMode;
import io.github.externalvnc.common.RemoteDisplayAdvice;
import io.github.externalvnc.common.TrafficControlStatus;
import io.github.externalvnc.service.SessionService;
import java.util.Objects;

/** Renders measured quality and lets the user confirm any suggested display change. */
final class ViewerAdaptiveQuality {
    private final Context context;
    private final SessionService sessions;
    private final MaterialButton smallerDisplay;
    private RemoteDisplayAdvice advice;

    ViewerAdaptiveQuality(LinearLayout panel, SessionService sessions) {
        context = panel.getContext();
        this.sessions = sessions;
        smallerDisplay = new MaterialButton(context, null, com.google.android.material.R.attr.materialButtonOutlinedStyle);
        smallerDisplay.setVisibility(View.GONE);
        smallerDisplay.setOnClickListener(view -> offer(advice));
        panel.addView(smallerDisplay, new LinearLayout.LayoutParams(-1, -2));
    }

    void render(StringBuilder text, QualityMode mode, TrafficControlStatus traffic) {
        var status = sessions.adaptiveStatus();
        text.append('\n').append(context.getString(R.string.adaptive_quality_mode,
                context.getText(QualityControls.modeLabel(mode))));
        text.append('\n').append(context.getString(R.string.frame_performance_bottleneck,
                context.getText(ViewerPerformanceDiagnostics.label(status.primary()))));
        if (status.secondary() != Bottleneck.UNKNOWN) {
            text.append('\n').append(context.getString(R.string.adaptive_secondary_bottleneck,
                    context.getText(ViewerPerformanceDiagnostics.label(status.secondary()))));
        }
        appendDecision(text, status.latest());
        if (traffic != null) appendState(text, traffic.state());
        renderAdvice(sessions.remoteDisplayAdvice());
    }

    private void appendState(StringBuilder text, TrafficControlStatus.State state) {
        int label = switch (state) {
            case PAUSED_BY_RECOVERY -> R.string.traffic_sidebar_paused_recovery;
            case PAUSED_BY_OUTPUT -> R.string.traffic_sidebar_paused_output;
            case PAUSED_BY_REMOTE_CONTROL -> R.string.traffic_sidebar_paused_remote;
            case CONTROL_LIMIT_REACHED -> R.string.traffic_sidebar_control_limit;
            case COOLDOWN -> R.string.traffic_sidebar_cooldown;
            default -> 0;
        };
        if (label != 0) text.append('\n').append(context.getText(label));
    }

    private void appendDecision(StringBuilder text, AdaptiveRateDecision decision) {
        if (decision == null) return;
        int axis = decision.axis() == AdaptiveRateDecision.Axis.PRESENTATION
                ? R.string.adaptive_presentation_axis : R.string.adaptive_request_axis;
        int result = switch (decision.result()) {
            case VERIFYING -> R.string.traffic_sidebar_action_verifying;
            case IMPROVED, PROBE_ACCEPTED -> R.string.adaptive_verified;
            case UNCHANGED -> R.string.adaptive_unchanged;
            case REGRESSED -> R.string.adaptive_regressed;
            case INSUFFICIENT_EVIDENCE -> R.string.adaptive_insufficient;
            case PROBE_REVERTED -> R.string.adaptive_probe_reverted;
            case CANCELLED -> R.string.adaptive_cancelled;
        };
        text.append('\n').append(context.getString(R.string.adaptive_rate_change, context.getText(axis),
                decision.before(), decision.target(), context.getText(result)));
    }

    private void renderAdvice(RemoteDisplayAdvice value) {
        if (Objects.equals(value, advice)) return;
        advice = value;
        smallerDisplay.setVisibility(value == null ? View.GONE : View.VISIBLE);
        if (value != null) smallerDisplay.setText(value.restore()
                ? R.string.adaptive_restore_display : R.string.adaptive_review_smaller_display);
    }

    private void offer(RemoteDisplayAdvice suggested) {
        if (suggested == null) return;
        int title = suggested.restore() ? R.string.adaptive_restore_display : R.string.adaptive_review_smaller_display;
        String message = suggested.restore()
                ? context.getString(R.string.adaptive_restore_display_detail, suggested.target().width, suggested.target().height)
                : context.getString(R.string.adaptive_smaller_display_detail, suggested.width(), suggested.height(),
                        suggested.target().width, suggested.target().height, suggested.pixelReductionPercent());
        new MaterialAlertDialogBuilder(context).setTitle(title).setMessage(message)
                .setNegativeButton(android.R.string.cancel, null)
                .setPositiveButton(R.string.remote_displays, (dialog, which) -> {
                    if (!sessions.acceptRemoteDisplayAdvice(suggested))
                        Toast.makeText(context, R.string.tools_display_failed, Toast.LENGTH_SHORT).show();
                }).show();
    }
}
