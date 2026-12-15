package io.github.externalvnc.controller;

import android.content.ClipData;
import android.content.ClipboardManager;
import android.net.Uri;
import android.os.Bundle;
import android.os.Build;
import android.os.PowerManager;
import android.widget.Button;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import androidx.activity.result.ActivityResultLauncher;
import androidx.activity.result.contract.ActivityResultContracts;
import androidx.appcompat.app.AppCompatActivity;
import androidx.lifecycle.Lifecycle;

import com.google.android.material.dialog.MaterialAlertDialogBuilder;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

import io.github.externalvnc.R;
import io.github.externalvnc.app.AppLog;
import io.github.externalvnc.app.CaptureScene;
import io.github.externalvnc.app.AppLog.Scope;
import io.github.externalvnc.app.AppLog.Selection;
import io.github.externalvnc.app.VncApplication;
import io.github.externalvnc.common.BusinessException;
import io.github.externalvnc.common.DiagnosticContext;
import io.github.externalvnc.common.LogLevel;

final class FeedbackDialog {
    private static final ThreadPoolExecutor DOCUMENTS = new ThreadPoolExecutor(1, 1, 0, TimeUnit.SECONDS,
            new ArrayBlockingQueue<>(4), task -> {
                Thread thread = new Thread(task, "vnc-feedback-document");
                thread.setDaemon(true);
                return thread;
            });
    private static final String EXPORT_STATE = "logExport";
    private static final Selection CURRENT_RUN = new Selection(Scope.CURRENT_RUN, DiagnosticContext.APP);
    private static final Selection CAPTURE = new Selection(Scope.PERFORMANCE_CAPTURE, DiagnosticContext.APP);

    private final AppCompatActivity activity;
    private final VncApplication application;
    private final AppLog logs;
    private final ActivityResultLauncher<String> export;
    private final FeedbackZipAction zip;
    private Selection pending;

    FeedbackDialog(AppCompatActivity activity, Bundle saved) {
        this.activity = activity;
        application = (VncApplication) activity.getApplication();
        logs = application.diagnostics();
        export = activity.registerForActivityResult(
                new ActivityResultContracts.CreateDocument("text/plain"), this::write);
        zip = new FeedbackZipAction(activity, this::captureEnvironment);
        Bundle job = saved == null ? null : saved.getBundle(EXPORT_STATE);
        if (job != null && logs.runId().equals(job.getString("run"))) {
            pending = new Selection(Scope.valueOf(job.getString("scope")),
                    new DiagnosticContext(job.getLong("session"), job.getLong("epoch"), job.getLong("generation")));
        }
    }

    void save(Bundle state) {
        if (pending == null) return;
        Bundle job = new Bundle();
        job.putString("run", logs.runId());
        job.putString("scope", pending.scope().name());
        job.putLong("session", pending.context().sessionId());
        job.putLong("epoch", pending.context().epoch());
        job.putLong("generation", pending.context().frameGeneration());
        state.putBundle(EXPORT_STATE, job);
    }

    void show() {
        String[] actions = {activity.getString(R.string.feedback_level, logs.level().name()),
                activity.getString(R.string.feedback_view), activity.getString(R.string.feedback_copy),
                activity.getString(R.string.feedback_export_zip), activity.getString(R.string.feedback_export),
                activity.getString(R.string.feedback_clear), activity.getString(R.string.feedback_performance)};
        new MaterialAlertDialogBuilder(activity).setTitle(R.string.feedback_title)
                .setItems(actions, (dialog, index) -> {
                    switch (index) {
                        case 0 -> showLevels();
                        case 1 -> preview();
                        case 2 -> copy();
                        case 3 -> zip.start();
                        case 4 -> selectScope();
                        case 5 -> confirmClear();
                        case 6 -> showPerformanceCapture();
                        default -> { }
                    }
                }).setNegativeButton(R.string.feedback_close, null).show();
    }

    private void showPerformanceCapture() {
        int[] labels = {R.string.feedback_capture_30, R.string.feedback_capture_60, R.string.feedback_capture_120,
                R.string.feedback_capture_status, R.string.feedback_capture_stop, R.string.feedback_capture_export,
                R.string.feedback_capture_soak, R.string.feedback_capture_mark};
        String[] actions = new String[labels.length];
        for (int i = 0; i < labels.length; i++) actions[i] = activity.getString(labels[i]);
        new MaterialAlertDialogBuilder(activity).setTitle(R.string.feedback_performance)
                .setItems(actions, (dialog, index) -> {
                    switch (index) {
                        case 0 -> startCapture(30);
                        case 1 -> startCapture(60);
                        case 2 -> startCapture(120);
                        case 3 -> captureStatus(false);
                        case 4 -> captureStatus(true);
                        case 5 -> launch(CAPTURE);
                        case 6 -> startCapture(7200);
                        case 7 -> selectScene(this::markScene);
                        default -> { }
                    }
                }).setNegativeButton(R.string.feedback_close, null).show();
    }

    private void selectScene(Consumer<CaptureScene> accept) {
        new MaterialAlertDialogBuilder(activity).setTitle(R.string.feedback_scene_title)
                .setItems(R.array.feedback_scenes, (dialog, index) -> accept.accept(CaptureScene.values()[index]))
                .setNegativeButton(android.R.string.cancel, null).show();
    }

    private void markScene(CaptureScene scene) {
        DiagnosticContext context = application.sessions().exportSession();
        background(BusinessException.Code.LOG_READ, () -> {
            boolean saved = logs.markPerformanceScene(context, scene);
            int message = saved ? R.string.feedback_scene_saved : R.string.feedback_scene_unavailable;
            deliver(() -> Toast.makeText(activity, message, Toast.LENGTH_LONG).show());
        });
    }

    private void startCapture(int seconds) {
        selectScene(scene -> startCapture(seconds, scene));
    }

    private void startCapture(int seconds, CaptureScene scene) {
        DiagnosticContext context = application.sessions().exportSession();
        if (context.sessionId() <= 0) {
            Toast.makeText(activity, R.string.feedback_capture_no_session, Toast.LENGTH_LONG).show();
            return;
        }
        if (logs.level() != LogLevel.DEBUG) {
            Toast.makeText(activity, R.string.feedback_capture_debug, Toast.LENGTH_LONG).show();
            return;
        }
        String environment = captureEnvironment();
        background(BusinessException.Code.LOG_READ, () -> {
            logs.startPerformanceCapture(seconds, context, environment, scene);
            deliver(() -> Toast.makeText(activity, activity.getString(R.string.feedback_capture_started, seconds),
                    Toast.LENGTH_LONG).show());
        });
    }

    private String captureEnvironment() {
        int thermal = -1;
        if (Build.VERSION.SDK_INT >= 29) {
            PowerManager power = activity.getSystemService(PowerManager.class);
            if (power != null) thermal = power.getCurrentThermalStatus();
        }
        return "model=" + Build.MODEL + " abi=" + String.join(",", Build.SUPPORTED_ABIS)
                + " initialThermalStatus=" + thermal + " network=operator_unlabelled";
    }

    private void captureStatus(boolean stop) {
        background(BusinessException.Code.LOG_READ, () -> {
            String status = logs.performanceCaptureStatus(stop);
            deliver(() -> new MaterialAlertDialogBuilder(activity).setTitle(R.string.feedback_performance)
                    .setMessage(status).setPositiveButton(R.string.feedback_close, null).show());
        });
    }

    private void selectScope() {
        DiagnosticContext session = application.sessions().exportSession();
        ScrollView scroll = new ScrollView(activity);
        var items = Ui.column(activity);
        scroll.addView(items);
        var scopeDialog = new MaterialAlertDialogBuilder(activity).setTitle(R.string.feedback_export_scope)
                .setView(scroll).setNegativeButton(android.R.string.cancel, null).create();
        Button current = scopeButton(R.string.feedback_current_run, items);
        current.setOnClickListener(view -> {
            scopeDialog.dismiss();
            launch(CURRENT_RUN);
        });
        Button connection = scopeButton(R.string.feedback_current_session, items);
        connection.setEnabled(session.sessionId() > 0);
        connection.setOnClickListener(view -> {
            scopeDialog.dismiss();
            launch(new Selection(Scope.CURRENT_SESSION, session));
        });
        scopeButton(R.string.feedback_all_history, items).setOnClickListener(view -> {
            scopeDialog.dismiss();
            launch(new Selection(Scope.ALL_HISTORY, DiagnosticContext.APP));
        });
        scopeDialog.show();
    }

    private Button scopeButton(int label, android.widget.LinearLayout parent) {
        Button button = new com.google.android.material.button.MaterialButton(activity, null,
                com.google.android.material.R.attr.materialButtonOutlinedStyle);
        button.setText(label);
        button.setMinHeight(Ui.dp(activity, 48));
        parent.addView(button);
        return button;
    }

    private void launch(Selection selection) {
        pending = selection;
        try {
            export.launch(logs.exportName());
        } catch (RuntimeException error) {
            pending = null;
            report(new BusinessException(BusinessException.Code.LOG_EXPORT, error));
        }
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

    private void confirmClear() {
        new MaterialAlertDialogBuilder(activity).setTitle(R.string.feedback_clear)
                .setMessage(R.string.feedback_clear_confirm)
                .setNegativeButton(android.R.string.cancel, null)
                .setPositiveButton(R.string.feedback_clear, (dialog, which) ->
                        background(BusinessException.Code.LOG_CLEAR, () -> {
                            logs.clear();
                            deliver(() -> Toast.makeText(activity, R.string.feedback_cleared, Toast.LENGTH_SHORT).show());
                        })).show();
    }

    private void read(int max, Consumer<String> callback) {
        background(BusinessException.Code.LOG_READ, () -> {
            String content = logs.snapshot(CURRENT_RUN, false);
            String result = content.length() > max ? activity.getString(R.string.feedback_truncated)
                    + "\n" + content.substring(content.length() - max) : content;
            deliver(() -> callback.accept(result));
        });
    }

    private void write(Uri uri) {
        Selection selection = pending;
        pending = null;
        if (uri == null) return;
        if (selection == null) {
            report(new BusinessException(BusinessException.Code.LOG_EXPORT));
            return;
        }
        background(BusinessException.Code.LOG_EXPORT, () -> {
            byte[] snapshot = logs.snapshot(selection, true).getBytes(StandardCharsets.UTF_8);
            try (OutputStream destination = application.getContentResolver().openOutputStream(uri, "wt")) {
                if (destination == null) throw new IOException("Document stream unavailable");
                destination.write(snapshot);
            }
            deliver(() -> Toast.makeText(activity, R.string.feedback_exported, Toast.LENGTH_SHORT).show());
        });
    }

    private void background(BusinessException.Code code, IoAction action) {
        try {
            DOCUMENTS.execute(() -> {
                try {
                    action.run();
                } catch (IOException | SecurityException error) {
                    BusinessException failure = new BusinessException(code, error);
                    logs.log(LogLevel.WARN, "LOG", AppLog.safeFailure(failure));
                    deliver(() -> Toast.makeText(activity, Ui.failureLabel(failure), Toast.LENGTH_LONG).show());
                }
            });
        } catch (RejectedExecutionException full) {
            report(new BusinessException(code, full));
        }
    }

    private void deliver(Runnable action) {
        activity.runOnUiThread(() -> {
            if (!activity.isFinishing() && !activity.isDestroyed()
                    && activity.getLifecycle().getCurrentState().isAtLeast(Lifecycle.State.STARTED))
                action.run();
        });
    }

    private void report(BusinessException error) {
        logs.log(LogLevel.WARN, "LOG", AppLog.safeFailure(error));
        Toast.makeText(activity, Ui.failureLabel(error), Toast.LENGTH_LONG).show();
    }

    @FunctionalInterface private interface IoAction {
        void run() throws IOException;
    }
}
