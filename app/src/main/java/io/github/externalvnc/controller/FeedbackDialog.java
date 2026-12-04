package io.github.externalvnc.controller;

import android.content.ClipData;
import android.content.ClipboardManager;
import android.net.Uri;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import androidx.appcompat.app.AppCompatActivity;

import com.google.android.material.dialog.MaterialAlertDialogBuilder;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;
import java.util.function.Consumer;

import io.github.externalvnc.R;
import io.github.externalvnc.app.AppLog;
import io.github.externalvnc.app.VncApplication;
import io.github.externalvnc.common.BusinessException;
import io.github.externalvnc.common.LogLevel;

final class FeedbackDialog {
    private final AppCompatActivity activity;
    private final VncApplication application;
    private final AppLog logs;
    private final Consumer<String> export;

    FeedbackDialog(AppCompatActivity activity, Consumer<String> export) {
        this.activity = activity;
        this.export = export;
        application = (VncApplication) activity.getApplication();
        logs = application.diagnostics();
    }

    void show() {
        String[] actions = {activity.getString(R.string.feedback_level, logs.level().name()),
                activity.getString(R.string.feedback_view), activity.getString(R.string.feedback_copy),
                activity.getString(R.string.feedback_export)};
        new MaterialAlertDialogBuilder(activity).setTitle(R.string.feedback_title)
                .setItems(actions, (dialog, index) -> {
                    switch (index) {
                        case 0 -> showLevels();
                        case 1 -> preview();
                        case 2 -> copy();
                        case 3 -> {
                            String timestamp = new SimpleDateFormat("yyyyMMdd-HHmmss", Locale.ROOT).format(new Date());
                            export.accept("oppo-pad-mini-vnc-" + timestamp + ".log");
                        }
                        default -> { }
                    }
                }).setNegativeButton(R.string.feedback_close, null).show();
    }

    private void showLevels() {
        LogLevel[] levels = LogLevel.values();
        String[] labels = new String[levels.length];
        for (int i = 0; i < levels.length; i++) labels[i] = levels[i].name();
        new MaterialAlertDialogBuilder(activity).setTitle(R.string.feedback_level_title)
                .setSingleChoiceItems(labels, logs.level().ordinal(), (dialog, index) -> {
                    application.setLogLevel(levels[index]);
                    dialog.dismiss();
                }).setNegativeButton(android.R.string.cancel, null).show();
    }

    private void preview() {
        read(65000, content -> {
            TextView text = Ui.text(activity, content, com.google.android.material.R.style.TextAppearance_Material3_BodySmall);
            int padding = Ui.dp(activity, 20);
            text.setPadding(padding, padding, padding, padding);
            text.setTextIsSelectable(true);
            ScrollView scroll = new ScrollView(activity);
            scroll.addView(text);
            new MaterialAlertDialogBuilder(activity).setTitle(R.string.feedback_preview_title).setView(scroll)
                    .setNeutralButton(R.string.feedback_copy, (dialog, which) -> copy())
                    .setPositiveButton(R.string.feedback_close, null).show();
        });
    }

    private void copy() {
        read(128000, content -> {
            try {
                ClipboardManager clipboard = activity.getSystemService(ClipboardManager.class);
                if (clipboard == null) throw new IllegalStateException("Clipboard unavailable");
                clipboard.setPrimaryClip(ClipData.newPlainText(activity.getText(R.string.feedback_title), content));
                Toast.makeText(activity, R.string.feedback_copied, Toast.LENGTH_SHORT).show();
            } catch (RuntimeException error) {
                report(new BusinessException(BusinessException.Code.LOG_COPY, error));
            }
        });
    }

    private void read(int max, Consumer<String> callback) {
        logs.runInBackground(() -> {
            try {
                String content = logs.snapshot();
                String result = content.length() > max ? activity.getString(R.string.feedback_truncated)
                        + "\n" + content.substring(content.length() - max) : content;
                deliver(() -> callback.accept(result));
            } catch (IOException error) {
                deliver(() -> report(new BusinessException(BusinessException.Code.LOG_READ, error)));
            }
        });
    }

    void write(Uri uri) {
        if (uri == null) return;
        logs.runInBackground(() -> {
            try {
                byte[] snapshot = logs.snapshot().getBytes(StandardCharsets.UTF_8);
                try (OutputStream destination = activity.getContentResolver().openOutputStream(uri)) {
                    if (destination == null) throw new IOException("Document stream unavailable");
                    destination.write(snapshot);
                }
                deliver(() -> Toast.makeText(activity, R.string.feedback_exported, Toast.LENGTH_SHORT).show());
            } catch (IOException | SecurityException error) {
                deliver(() -> report(new BusinessException(BusinessException.Code.LOG_EXPORT, error)));
            }
        });
    }

    private void deliver(Runnable action) {
        activity.runOnUiThread(() -> {
            if (!activity.isFinishing() && !activity.isDestroyed()
                    && activity.getLifecycle().getCurrentState().isAtLeast(androidx.lifecycle.Lifecycle.State.RESUMED))
                action.run();
        });
    }

    void report(BusinessException error) {
        logs.log(LogLevel.WARN, "LOG", AppLog.safeFailure(error));
        Toast.makeText(activity, Ui.failureLabel(error), Toast.LENGTH_LONG).show();
    }
}
