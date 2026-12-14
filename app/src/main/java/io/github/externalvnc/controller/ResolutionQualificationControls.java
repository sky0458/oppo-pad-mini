package io.github.externalvnc.controller;

import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.Toast;
import com.google.android.material.button.MaterialButton;
import com.google.android.material.dialog.MaterialAlertDialogBuilder;
import io.github.externalvnc.BuildConfig;
import io.github.externalvnc.R;
import io.github.externalvnc.service.AdaptiveResolution;

/** The diagnostic and production packages share proof only through deliberate user copy/paste. */
final class ResolutionQualificationControls extends LinearLayout {
    private final AdaptiveResolution.Controls resolution;
    private final MaterialButton action;

    ResolutionQualificationControls(Context context, AdaptiveResolution.Controls resolution) {
        super(context);
        this.resolution = resolution;
        setOrientation(VERTICAL);
        action = new MaterialButton(context, null, com.google.android.material.R.attr.materialButtonOutlinedStyle);
        action.setOnClickListener(view -> act());
        addView(action);
        render();
    }

    void render() {
        if (BuildConfig.RESOLUTION_DIAGNOSTIC) {
            action.setText(R.string.resolution_copy_verification);
            action.setVisibility(resolution.exportProof().get() == null ? GONE : VISIBLE);
        } else {
            action.setVisibility(resolution.smooth().getAsBoolean() ? VISIBLE : GONE);
            action.setText(resolution.enabled().getAsBoolean() ? R.string.resolution_disable_auto : R.string.resolution_enable_auto);
        }
    }

    private void act() {
        if (BuildConfig.RESOLUTION_DIAGNOSTIC) {
            copyProof();
        } else if (resolution.enabled().getAsBoolean()) {
            resolution.stop().run();
        } else {
            importProof();
        }
        render();
    }

    private void copyProof() {
        var clipboard = getContext().getSystemService(ClipboardManager.class);
        String proof = resolution.exportProof().get();
        if (clipboard == null || proof == null) return;
        clipboard.setPrimaryClip(ClipData.newPlainText(getContext().getText(R.string.resolution_copy_verification), proof));
        Toast.makeText(getContext(), R.string.resolution_verification_copied, Toast.LENGTH_SHORT).show();
    }

    private void importProof() {
        var input = new EditText(getContext());
        input.setSingleLine();
        input.setHint(R.string.resolution_verification_hint);
        input.setFilters(new android.text.InputFilter[]{new android.text.InputFilter.LengthFilter(96)});
        new MaterialAlertDialogBuilder(getContext())
                .setTitle(R.string.resolution_enable_auto)
                .setMessage(R.string.resolution_auto_consent)
                .setView(input)
                .setNegativeButton(android.R.string.cancel, null)
                .setPositiveButton(android.R.string.ok, (dialog, button) -> {
                    boolean enabled = resolution.enable().test(input.getText().toString());
                    Toast.makeText(getContext(), enabled ? R.string.resolution_auto_enabled
                            : R.string.resolution_verification_needed, Toast.LENGTH_LONG).show();
                    render();
                }).show();
    }
}
