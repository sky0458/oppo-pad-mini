package io.github.externalvnc.app;

import android.app.Activity;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.os.Bundle;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import io.github.externalvnc.R;
import io.github.externalvnc.common.DiagnosticContext;
import io.github.externalvnc.common.LogLevel;
import io.github.externalvnc.domain.VideoCodecProof;
import io.github.externalvnc.repo.manager.mediacodec.AndroidCodecProofDevice;
import io.github.externalvnc.service.VideoCodecDiagnosticService;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;

/** Launcher in the separate diagnostic APK. Ignores incoming extras and runs only the bundled clip. */
public final class HpCodecDiagnosticActivity extends Activity {
    private final ExecutorService worker = Executors.newSingleThreadExecutor();
    private VideoCodecDiagnosticService service;
    private TextView status;
    private Button run, copy;
    private AtomicBoolean active;

    @Override protected void onCreate(Bundle state) {
        super.onCreate(state);
        var resources = getApplication().getResources();
        service = new VideoCodecDiagnosticService(new VideoCodecProof(() -> AndroidCodecProofDevice.open(resources)));
        var panel = new LinearLayout(this);
        panel.setOrientation(LinearLayout.VERTICAL);
        int pad = (int) (24 * getResources().getDisplayMetrics().density);
        panel.setPadding(pad, pad * 2, pad, pad * 2);
        var title = new TextView(this);
        title.setText(R.string.hp_codec_purpose);
        panel.addView(title);
        var identity = new TextView(this);
        identity.setText(buildInfo().diagnosticSummary());
        identity.setTextIsSelectable(true);
        panel.addView(identity);
        run = new Button(this);
        run.setText(R.string.hp_codec_run);
        run.setOnClickListener(v -> begin());
        panel.addView(run);
        status = new TextView(this);
        status.setText(R.string.hp_codec_waiting);
        status.setTextIsSelectable(true);
        panel.addView(status);
        copy = new Button(this);
        copy.setText(R.string.hp_codec_copy);
        copy.setEnabled(false);
        copy.setOnClickListener(v -> copyReport());
        panel.addView(copy);
        var scroll = new ScrollView(this);
        scroll.addView(panel);
        setContentView(scroll);
    }

    private AppBuildInfo buildInfo() {
        return ((VncApplication) getApplication()).buildInfo();
    }

    private void begin() {
        if (active != null) return;
        AtomicBoolean token = new AtomicBoolean();
        active = token;
        run.setEnabled(false);
        copy.setEnabled(false);
        status.setText(R.string.hp_codec_running);
        worker.execute(() -> {
            var result = service.run(token::get);
            runOnUiThread(() -> complete(token, result));
        });
    }

    private void complete(AtomicBoolean token, VideoCodecDiagnosticService.Report result) {
        if (active != token || token.get() || isFinishing()) return;
        active = null;
        run.setEnabled(true);
        copy.setEnabled(true);
        int headline = result.passed() ? R.string.hp_codec_passed : R.string.hp_codec_failed;
        status.setText(getString(headline) + "\n" + result.detail());
        var app = (VncApplication) getApplication();
        app.diagnostics().log(result.passed() ? LogLevel.INFO : LogLevel.WARN, "HP_MEDIA", DiagnosticContext.APP,
                true, "sha=" + buildInfo().shortCommit() + " passed=" + result.passed() + " "
                        + result.detail().replace('\n', ' '));
    }

    private void copyReport() {
        var clipboard = getSystemService(ClipboardManager.class);
        if (clipboard != null) clipboard.setPrimaryClip(ClipData.newPlainText(getString(R.string.hp_codec_title),
                buildInfo().diagnosticSummary() + "\n" + status.getText()));
    }

    @Override protected void onStop() {
        if (active != null) {
            active.set(true);
            active = null;
            status.setText(R.string.hp_codec_cancelled);
            run.setEnabled(true);
        }
        super.onStop();
    }

    @Override protected void onDestroy() {
        if (active != null) active.set(true);
        worker.shutdownNow();
        super.onDestroy();
    }
}
