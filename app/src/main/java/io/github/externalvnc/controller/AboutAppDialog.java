package io.github.externalvnc.controller;

import android.content.ActivityNotFoundException;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Intent;
import android.net.Uri;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.Toast;
import androidx.appcompat.app.AppCompatActivity;

import com.google.android.material.button.MaterialButton;
import com.google.android.material.dialog.MaterialAlertDialogBuilder;

import io.github.externalvnc.R;
import io.github.externalvnc.app.AppBuildInfo;

final class AboutAppDialog {
    private AboutAppDialog() { }

    static void show(AppCompatActivity activity, AppBuildInfo info) {
        var column = Ui.column(activity);
        int padding = Ui.dp(activity, 24);
        column.setPadding(padding, 0, padding, padding);
        ImageView icon = new ImageView(activity);
        icon.setImageDrawable(activity.getApplicationInfo().loadIcon(activity.getPackageManager()));
        int iconSize = Ui.dp(activity, 48);
        column.addView(icon, new LinearLayout.LayoutParams(iconSize, iconSize));
        var identity = Ui.text(activity, activity.getString(R.string.about_identity, info.appName(),
                info.applicationId(), info.versionName(), info.versionCode(), info.shortCommit(), info.buildTime(),
                info.buildType(), info.worktree(), info.androidVersion(), info.androidApi()),
                com.google.android.material.R.style.TextAppearance_Material3_BodyMedium);
        identity.setTextIsSelectable(true);
        column.addView(identity);
        action(activity, column, R.string.about_copy_sha, () -> copy(activity, info.commitSha()));
        action(activity, column, R.string.about_copy_version, () -> copy(activity, info.versionSummary()));
        action(activity, column, R.string.about_copy_diagnostics, () -> copy(activity, info.diagnosticSummary()));
        action(activity, column, R.string.about_open_project, () -> openProject(activity));
        ScrollView scroll = new ScrollView(activity);
        scroll.addView(column);
        new MaterialAlertDialogBuilder(activity).setTitle(R.string.about_app).setView(scroll)
                .setPositiveButton(R.string.feedback_close, null).show();
    }

    private static void action(AppCompatActivity activity, LinearLayout column, int title, Runnable action) {
        var button = new MaterialButton(activity, null, com.google.android.material.R.attr.materialButtonOutlinedStyle);
        button.setText(title);
        button.setOnClickListener(view -> action.run());
        column.addView(button);
    }

    private static void copy(AppCompatActivity activity, String content) {
        var clipboard = activity.getSystemService(ClipboardManager.class);
        if (clipboard == null) {
            Toast.makeText(activity, R.string.error_log_copy, Toast.LENGTH_SHORT).show();
            return;
        }
        clipboard.setPrimaryClip(ClipData.newPlainText(activity.getText(R.string.about_app), content));
        Toast.makeText(activity, R.string.feedback_copied, Toast.LENGTH_SHORT).show();
    }

    private static void openProject(AppCompatActivity activity) {
        try {
            activity.startActivity(new Intent(Intent.ACTION_VIEW, Uri.parse(AppBuildInfo.PROJECT_URL)));
        } catch (ActivityNotFoundException unavailable) {
            Toast.makeText(activity, R.string.about_no_browser, Toast.LENGTH_SHORT).show();
        }
    }
}
