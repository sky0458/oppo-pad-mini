package io.github.externalvnc.controller;

import android.content.Context;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;

import com.google.android.material.button.MaterialButton;
import com.google.android.material.dialog.MaterialAlertDialogBuilder;
import io.github.externalvnc.R;
import io.github.externalvnc.common.RemoteResolution;
import io.github.externalvnc.common.RemoteResolution.Size;
import io.github.externalvnc.common.ResolutionEvidence;
import io.github.externalvnc.common.ResolutionEvidence.Admission;
import java.util.List;
import java.util.function.BiPredicate;
import java.util.stream.Collectors;
import java.util.function.Predicate;

/** Displays observed protocol evidence and asks for consent for one diagnostic target at a time. */
final class ResolutionPanel extends LinearLayout {
    private static final List<Size> CANDIDATES = List.of(new Size(2560, 1440), new Size(1920, 1080),
            new Size(1600, 900), new Size(1280, 720));

    private final TextView detail;
    private final MaterialButton probe, restore;
    private final BiPredicate<ResolutionEvidence, Size> request;
    private final Predicate<ResolutionEvidence> restoreOriginal;
    private ResolutionEvidence evidence;

    ResolutionPanel(Context context, BiPredicate<ResolutionEvidence, Size> request,
                    Predicate<ResolutionEvidence> restoreOriginal) {
        super(context);
        this.request = request;
        this.restoreOriginal = restoreOriginal;
        setOrientation(VERTICAL);
        detail = Ui.text(context, "", com.google.android.material.R.style.TextAppearance_Material3_BodyMedium);
        addView(detail);
        probe = action(R.string.resolution_probe_choose, this::choose);
        restore = action(R.string.remote_resolution_restore, this::confirmRestore);
        render(ResolutionEvidence.disconnected());
    }

    void render(ResolutionEvidence current) {
        if (current.equals(evidence)) return;
        evidence = current;
        String layout = current.screenCount() > 0 ? Integer.toString(current.screenCount())
                : getContext().getString(R.string.quality_unknown);
        detail.setText(getContext().getString(R.string.resolution_evidence, current.width(), current.height(),
                current.apple() ? "Apple ARD" : "RFB",
                getContext().getText(current.extendedObserved() ? R.string.resolution_seen : R.string.resolution_not_seen),
                layout, getContext().getText(admission(current.admission())), verified(current.transaction()), result(current)));
        boolean ready = current.admission() == Admission.READY;
        probe.setVisibility(ready && !current.transaction().canRestore() ? VISIBLE : GONE);
        restore.setVisibility(ready && current.transaction().canRestore() ? VISIBLE : GONE);
    }

    private static int admission(Admission status) {
        return switch (status) {
            case DISCONNECTED -> R.string.resolution_disconnected;
            case RELEASE_UNVERIFIED -> R.string.resolution_release_unverified;
            case EXTENDED_UNOBSERVED -> R.string.resolution_missing_layout;
            case STALE_LAYOUT -> R.string.resolution_stale_layout;
            case SINGLE_SCREEN_REQUIRED -> R.string.resolution_single_required;
            case TRANSPORT_BUSY -> R.string.resolution_busy;
            case PREVIOUS_UNCONFIRMED -> R.string.remote_resolution_unconfirmed;
            case READY -> R.string.resolution_probe_available;
        };
    }

    private String verified(RemoteResolution current) {
        if (current.verifiedModes().isEmpty()) return getContext().getString(R.string.resolution_modes_none);
        return current.verifiedModes().stream().map(ResolutionPanel::size).collect(Collectors.joining(" / "));
    }

    private String result(ResolutionEvidence current) {
        var transaction = current.transaction();
        return switch (transaction.phase()) {
            case QUEUED, SENDING, WAITING_GEOMETRY, WAITING_BASELINE ->
                    getContext().getString(R.string.remote_resolution_pending);
            case EFFECTIVE -> getContext().getString(transaction.canRestore()
                    ? R.string.resolution_frame_verified : R.string.resolution_restore_verified, size(transaction.target()));
            case REJECTED -> current.serverStatus() < 0 ? getContext().getString(R.string.remote_resolution_rejected)
                    : getContext().getString(R.string.resolution_server_rejected, current.serverStatus());
            case UNCONFIRMED -> getContext().getString(R.string.remote_resolution_unconfirmed);
            default -> getContext().getString(R.string.resolution_not_attempted);
        };
    }

    private void choose() {
        ResolutionEvidence consent = evidence;
        List<Size> options = CANDIDATES.stream()
                .filter(option -> option.width() != consent.width() || option.height() != consent.height())
                .collect(Collectors.toList());
        String[] labels = options.stream().map(ResolutionPanel::size).toArray(String[]::new);
        new MaterialAlertDialogBuilder(getContext()).setTitle(R.string.resolution_probe_choose)
                .setItems(labels, (dialog, index) -> confirmTarget(consent, options.get(index)))
                .setNegativeButton(android.R.string.cancel, null).show();
    }

    private void confirmTarget(ResolutionEvidence consent, Size target) {
        new MaterialAlertDialogBuilder(getContext()).setTitle(R.string.remote_resolution_title)
                .setMessage(getContext().getString(R.string.remote_resolution_confirm, target.width(), target.height()))
                .setNegativeButton(android.R.string.cancel, null)
                .setPositiveButton(android.R.string.ok, (dialog, which) -> outcome(request.test(consent, target))).show();
    }

    private void confirmRestore() {
        ResolutionEvidence consent = evidence;
        new MaterialAlertDialogBuilder(getContext()).setTitle(R.string.remote_resolution_restore)
                .setMessage(R.string.remote_resolution_restore_confirm)
                .setNegativeButton(android.R.string.cancel, null)
                .setPositiveButton(android.R.string.ok, (dialog, which) -> outcome(restoreOriginal.test(consent))).show();
    }

    private void outcome(boolean accepted) {
        Toast.makeText(getContext(), accepted ? R.string.remote_resolution_pending
                : R.string.resolution_consent_expired, Toast.LENGTH_SHORT).show();
    }

    private MaterialButton action(int label, Runnable run) {
        var button = new MaterialButton(getContext(), null, com.google.android.material.R.attr.materialButtonOutlinedStyle);
        button.setText(label);
        button.setOnClickListener(view -> run.run());
        addView(button);
        return button;
    }

    private static String size(Size size) { return size.width() + "×" + size.height(); }
}
