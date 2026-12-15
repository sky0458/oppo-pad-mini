package io.github.externalvnc.controller;

import android.Manifest;
import android.content.pm.PackageManager;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.widget.Toast;
import androidx.activity.result.ActivityResultLauncher;
import androidx.activity.result.contract.ActivityResultContracts;
import androidx.appcompat.app.AppCompatActivity;
import androidx.core.content.ContextCompat;
import io.github.externalvnc.R;
import io.github.externalvnc.app.AppLog;
import io.github.externalvnc.app.VncApplication;
import io.github.externalvnc.common.BusinessException;
import io.github.externalvnc.common.LogLevel;
import java.io.IOException;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Supplier;

/** The process owns a bounded export across activity recreation; no file work on UI. */
final class FeedbackZipAction {
    private static final AtomicBoolean ACTIVE = new AtomicBoolean();
    private static final ScheduledThreadPoolExecutor IO = new ScheduledThreadPoolExecutor(1, task -> {
        Thread thread = new Thread(task, "vnc-diagnostic-zip");
        thread.setDaemon(true);
        return thread;
    });
    private static final Handler MAIN = new Handler(Looper.getMainLooper());

    private final VncApplication application;
    private final Supplier<String> environment;
    private final ActivityResultLauncher<String> permission;

    FeedbackZipAction(AppCompatActivity activity, Supplier<String> environment) {
        application = (VncApplication) activity.getApplication();
        this.environment = environment;
        permission = activity.registerForActivityResult(new ActivityResultContracts.RequestPermission(), granted -> {
            if (granted) enqueue();
            else toast(application, application.getString(R.string.feedback_zip_permission));
        });
    }

    void start() {
        if (Build.VERSION.SDK_INT >= 29 || ContextCompat.checkSelfPermission(application,
                Manifest.permission.WRITE_EXTERNAL_STORAGE) == PackageManager.PERMISSION_GRANTED) {
            enqueue();
        } else {
            permission.launch(Manifest.permission.WRITE_EXTERNAL_STORAGE);
        }
    }

    private void enqueue() {
        if (!ACTIVE.compareAndSet(false, true)) {
            toast(application, application.getString(R.string.feedback_zip_busy));
            return;
        }
        var app = application;
        try {
            String captureEnvironment = environment.get();
            IO.execute(() -> prepare(app, captureEnvironment));
            toast(app, app.getString(R.string.feedback_zip_working));
        } catch (RuntimeException failure) {
            fail(app, failure);
        }
    }

    private static void prepare(VncApplication app, String environment) {
        try {
            var request = app.diagnostics().prepareArchive(app.sessions().exportSession(), environment);
            IO.schedule(() -> write(app, request), request.waitNs(), TimeUnit.NANOSECONDS);
        } catch (IOException | RuntimeException failure) {
            fail(app, failure);
        }
    }

    private static void write(VncApplication app, AppLog.ArchiveRequest request) {
        try {
            var archive = app.diagnostics().archive(request);
            DiagnosticDownloads.save(app.getContentResolver(), archive);
            ACTIVE.set(false);
            int saved = archive.hasPerformanceCapture() ? R.string.feedback_zip_saved : R.string.feedback_zip_logs_only;
            toast(app, app.getString(saved, archive.fileName()));
        } catch (IOException | RuntimeException failure) {
            fail(app, failure);
        }
    }

    private static void fail(VncApplication app, Exception error) {
        ACTIVE.set(false);
        var failure = new BusinessException(BusinessException.Code.LOG_EXPORT, error);
        app.diagnostics().log(LogLevel.WARN, "LOG", AppLog.safeFailure(failure));
        toast(app, app.getString(R.string.feedback_zip_failed));
    }

    private static void toast(VncApplication app, String text) {
        MAIN.post(() -> Toast.makeText(app, text, Toast.LENGTH_LONG).show());
    }
}
