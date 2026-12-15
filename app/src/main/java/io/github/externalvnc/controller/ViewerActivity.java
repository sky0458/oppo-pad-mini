package io.github.externalvnc.controller;

import io.github.externalvnc.common.TrackpadPinchAction;
import io.github.externalvnc.common.TrackpadSwipe;

import android.content.Context;
import android.content.Intent;
import android.hardware.display.DisplayManager;
import android.os.Bundle;
import android.text.InputType;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.view.Display;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.View;
import android.view.WindowInsets;
import android.view.WindowManager;
import android.widget.ArrayAdapter;
import android.widget.Button;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.Spinner;
import android.widget.TextView;
import android.widget.EditText;

import androidx.activity.OnBackPressedCallback;
import androidx.appcompat.app.AppCompatActivity;

import com.google.android.material.button.MaterialButton;
import com.google.android.material.dialog.MaterialAlertDialogBuilder;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Objects;

import io.github.externalvnc.R;
import io.github.externalvnc.app.AppLog;
import io.github.externalvnc.app.VncApplication;
import io.github.externalvnc.common.BusinessException;
import io.github.externalvnc.common.BusinessException.Code;
import io.github.externalvnc.common.EncodingCapabilities;
import io.github.externalvnc.common.EncodingMode;
import io.github.externalvnc.common.EncodingStatistics;
import io.github.externalvnc.common.FrameHealthState;
import io.github.externalvnc.common.FramePipelineProgress;
import io.github.externalvnc.common.FrameRecoveryLevel;
import io.github.externalvnc.common.FrameRecoveryStatus;
import io.github.externalvnc.common.FrameRefreshState;
import io.github.externalvnc.common.FrameSyncState;
import io.github.externalvnc.common.ConnectionHealth;
import io.github.externalvnc.common.QualitySettings;
import io.github.externalvnc.common.SessionMetrics;
import io.github.externalvnc.common.LogLevel;
import io.github.externalvnc.common.RemoteDisplay;
import io.github.externalvnc.common.DisplaySelection;
import io.github.externalvnc.common.DisplaySelection.Crop;
import io.github.externalvnc.common.DisplaySelection.Target;
import io.github.externalvnc.controller.SessionControlOverlay.Category;
import io.github.externalvnc.common.ViewerSettings;
import io.github.externalvnc.common.InputSource;
import io.github.externalvnc.service.SessionService;

/** The Activity owns Android windows and input focus. The process owns the VNC session. */
public final class ViewerActivity extends AppCompatActivity implements DisplayManager.DisplayListener,
        SessionService.Observer, TouchGesture.Input {
    static final String EXTRA_SESSION_ID = "sessionId";
    static final int RESULT_CONNECTION_LOST = RESULT_FIRST_USER;
    private static final String EXTRA_DIAGNOSTICS = "externalDiagnostics";

    static Intent sessionIntent(Context context, long id) {
        return new Intent(context, ViewerActivity.class).putExtra(EXTRA_SESSION_ID, id);
    }

    static Intent diagnosticsIntent(Context context) {
        return new Intent(context, ViewerActivity.class).putExtra(EXTRA_DIAGNOSTICS, true);
    }

    private long sessionId;
    private boolean diagnosticMode;
    private static final int PAD = -1;
    private final Handler ui = new Handler(Looper.getMainLooper());
    private final List<Display> displays = new ArrayList<>();
    private final DesktopImage image = new DesktopImage();
    private SessionService sessions;
    private ViewerFramePresenter framePresenter;
    private DesktopOutput padOutput;
    private Button patternButton;
    private final ViewerTouchMode touchMode = new ViewerTouchMode();
    private boolean resumed, restoring, serverPush;
    private long lastDrawLogMs, outputGeneration;
    private boolean outputSwitching;

    private DisplayManager displayManager;
    private Spinner displaySelector;
    private boolean keyboardVisible;
    private SessionSurfaceLayout surface;
    private SessionControlOverlay controlOverlay;
    private FeedbackDialog feedback;
    private FloatingKeyboardView onscreenKeyboard;
    private AppLog diagnostics;
    private TextView statusLabel;
    private Button scaleButton, captureButton;
    private Button refreshButton, retryButton, statsButton, exitButton, keyboardButton;
    private TextView advancedStats, endpoint;
    private boolean expandedStats;
    private LinearLayout remoteDisplayList;
    private TextView remoteDisplaySummary, switchNotice;
    private ResolutionPanel resolutionPanel;
    private ResolutionQualificationControls resolutionQualification;
    private final Runnable hideSwitchNotice = () -> switchNotice.setVisibility(View.GONE);
    private List<RemoteDisplay> renderedDisplays = null;
    private DisplaySelection lastDisplaySelection;
    private TextView fpsStatus;
    private ViewerAdaptiveQuality adaptiveQuality;
    private TouchpadView touchpad;
    private ExternalPresentation presentation;
    private InputTestPresentation inputTestPresentation;
    private Button inputTestButton;
    private int scaleMode;
    private int pressedButtons;
    private int targetFps = 30;
    private float cursorScale = 1f;
    private final PointerSamples capturedMotion = new PointerSamples();
    private boolean immersiveMouse = true;
    @Override public void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        VncApplication application = (VncApplication) getApplication();
        sessions = application.sessions();
        framePresenter = new ViewerFramePresenter(sessions, image, this::activeOutput,
                this::cancelInput, this::updateInputFocus, this::showDrawingFailure);
        diagnostics = application.diagnostics();
        sessionId = getIntent().getLongExtra(EXTRA_SESSION_ID, 0);
        diagnosticMode = getIntent().getBooleanExtra(EXTRA_DIAGNOSTICS, false);
        if (diagnosticMode ? sessions.active() : !hasCurrentSession()) {
            if (sessions.id() == sessionId && sessions.state() == SessionService.State.FAILED)
                setResult(RESULT_CONNECTION_LOST, new Intent().putExtra(EXTRA_SESSION_ID, sessionId));
            finish();
            return;
        }
        ViewerSettings options = sessions.viewerSettings();
        touchMode.selected = options.touchMode;
        image.renderProfile = options.renderProfile;
        targetFps = options.targetFps;
        cursorScale = options.cursorScale;
        immersiveMouse = options.immersiveMouse;
        restoring = !diagnosticMode && savedInstanceState != null
                && savedInstanceState.getLong("session") == sessionId;
        if (restoring) {
            touchMode.restore(savedInstanceState.getString("touchMode"));
            immersiveMouse = savedInstanceState.getBoolean("immersiveMouse", immersiveMouse);
        }
        feedback = new FeedbackDialog(this, savedInstanceState);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        displayManager = (DisplayManager) getSystemService(DISPLAY_SERVICE);
        displayManager.registerDisplayListener(this, ui);
        buildInterface(options);
        refreshDisplays();
        image.cursorScale = cursorScale;
        updateCaptureButton();
        if (restoring) {
            onscreenKeyboard.restorePosition(savedInstanceState);
            setScaleMode(savedInstanceState.getInt("scale"));
            int displayId = savedInstanceState.getInt("output", PAD);
            if (displayId != PAD) selectOutput(displayId);
        }
        updateOutput();
        if (diagnosticMode) {
            image.message = getString(R.string.external_test_help);
            status(image.message);
            controlOverlay.open();
        } else {
            sessions.attach(this, true);
            touchpad.requestFocus();
            if (restoring && savedInstanceState.getBoolean("keyboard")) toggleOnscreenKeyboard();
        }
        restoring = false;
        getOnBackPressedDispatcher().addCallback(this, new OnBackPressedCallback(true) {
            @Override public void handleOnBackPressed() {
                if (controlOverlay.openOrOpening()) controlOverlay.close();
                else if (keyboardVisible) {
                    hideOnscreenKeyboard();
                    requestImmersiveCapture();
                } else leaveViewer();
            }
        });
    }

    private boolean hasCurrentSession() {
        return sessionId != 0 && sessions.id() == sessionId && switch (sessions.state()) {
            case CONNECTED, RECONNECT_WAIT, RECONNECTING -> true;
            case FAILED -> sessions.canRetry();
            default -> false;
        };
    }

    @Override protected void onSaveInstanceState(Bundle out) {
        super.onSaveInstanceState(out);
        out.putLong("session", sessionId);
        out.putInt("output", outputId());
        out.putInt("scale", scaleMode);
        if (feedback != null) feedback.save(out);
        if (onscreenKeyboard != null) onscreenKeyboard.savePosition(out);
        out.putBoolean("keyboard", keyboardVisible);
        out.putString("touchMode", touchMode.selected.name());
        out.putBoolean("immersiveMouse", immersiveMouse);
    }

    private void buildInterface(ViewerSettings options) {
        surface = new SessionSurfaceLayout(this);
        surface.setBackgroundColor(0xff1f2b38);
        setContentView(surface);
        padOutput = new DesktopOutput(this, image, this::showDrawingFailure, this::logDrawnFrame, this::nativeSurfaceChanged);
        padOutput.setId(R.id.pad_desktop);
        surface.addView(padOutput, new FrameLayout.LayoutParams(-1, -1));
        touchpad = new TouchpadView(this, image, this);
        touchpad.setTrackpadSettings(options.trackpad);
        touchpad.setId(R.id.control_surface);
        touchpad.setOnFocusChangeListener((view, focused) -> {
            if (!focused) cancelInput();
            updateInputFocus();
        });
        surface.addView(touchpad, new FrameLayout.LayoutParams(-1, -1));
        addKeyboard(options);

        switchNotice = label("", 14);
        switchNotice.setId(R.id.tools_status);
        switchNotice.setBackgroundColor(Ui.color(this, com.google.android.material.R.attr.colorSurface));
        switchNotice.setTextColor(Ui.color(this, com.google.android.material.R.attr.colorOnSurface));
        switchNotice.setPadding(dp(12), dp(8), dp(12), dp(8));
        switchNotice.setVisibility(View.GONE);
        var noticePosition = new FrameLayout.LayoutParams(-2, -2, Gravity.BOTTOM | Gravity.CENTER_HORIZONTAL);
        noticePosition.bottomMargin = dp(24);
        surface.addView(switchNotice, noticePosition);
        controlOverlay = new SessionControlOverlay(this, diagnosticMode ? 1f : options.buttonOpacity, diagnosticMode,
                this::controlsOpened, this::controlsClosed, this::renderControlPanel,
                direction -> sessions.stepRemoteDisplay(direction));
        surface.addView(controlOverlay, new FrameLayout.LayoutParams(-1, -1));
        surface.installControls(controlOverlay, onscreenKeyboard);

        buildDisplayPanel(controlOverlay.panel(Category.DISPLAY));
        if (!diagnosticMode) {
            buildOperationPanel(controlOverlay.panel(Category.OPERATE));
            buildKeyboardPanel(controlOverlay.panel(Category.KEYBOARD));
            buildQualityPanel(controlOverlay.panel(Category.QUALITY), options);
            buildMorePanel(controlOverlay.panel(Category.MORE), options);
        }
        configureCapture();
    }

    private void addKeyboard(ViewerSettings options) {
        onscreenKeyboard = new FloatingKeyboardView(this, options.keyboard, (sym, down) -> {
            sessions.input().captured(InputSource.VIRTUAL_KEYBOARD, 0, -1L);
            sessions.key(sym, down);
        }, this::toggleOnscreenKeyboard);
        onscreenKeyboard.setId(R.id.tools_onscreen_keyboard);
        onscreenKeyboard.setVisibility(View.GONE);
        surface.addView(onscreenKeyboard, new FrameLayout.LayoutParams(-2, -2, Gravity.TOP | Gravity.LEFT));
    }

    private void buildOperationPanel(LinearLayout layout) {
        statusLabel = label("", 14);
        layout.addView(statusLabel);
        endpoint = label("", 14);
        layout.addView(endpoint);
        refreshButton = panelAction(layout, R.string.session_redraw, () -> {
            prepareImageRecovery();
            if (!sessions.refreshAndRebuild()) status(getString(R.string.session_disconnected));
        });
        retryButton = panelAction(layout, R.string.session_retry_now, sessions::retryNow);
        touchMode.standard = panelAction(layout, R.string.relative_touch, () -> {
            touchMode.toggleStandard();
            updateOutput();
        });
        captureButton = panelAction(layout, R.string.enable_capture, this::toggleCapture);
        exitButton = panelAction(layout, R.string.disconnect, this::leaveViewer);
    }

    private void buildKeyboardPanel(LinearLayout layout) {
        keyboardButton = panelAction(layout, R.string.tools_keyboard_open, this::toggleOnscreenKeyboard);
        var mapping = new com.google.android.material.materialswitch.MaterialSwitch(this);
        mapping.setId(R.id.tools_keyboard_swap_alt_command);
        mapping.setText(R.string.tools_keyboard_swap_alt_command);
        mapping.setChecked(sessions.viewerSettings().keyboard.swapAltCommand());
        mapping.setOnCheckedChangeListener((view, checked) -> {
            onscreenKeyboard.releaseModifiers();
            sessions.changeKeyboardMapping(checked);
            onscreenKeyboard.setSwapAltCommand(checked);
        });
        layout.addView(mapping);
        layout.addView(label(getString(R.string.tools_keyboard_help), 14));
    }

    private void buildDisplayPanel(LinearLayout layout) {
        if (!diagnosticMode) {
            section(layout, R.string.session_displays_section);
            remoteDisplaySummary = label("", 14);
            layout.addView(remoteDisplaySummary);
            panelAction(layout, R.string.tools_display_combined, () -> sessions.selectRemoteDisplay(null));
            remoteDisplayList = Ui.column(this);
            remoteDisplayList.setId(R.id.tools_remote_display_list);
            layout.addView(remoteDisplayList);
            panelAction(layout, R.string.tools_crop_custom, this::showCustomRemoteViewport);
            LinearLayout halves = row(layout);
            button(halves, getString(R.string.tools_crop_left), 1).setOnClickListener(view -> cropHalf(false));
            button(halves, getString(R.string.tools_crop_right), 1).setOnClickListener(view -> cropHalf(true));
        } else {
            statusLabel = label("", 14);
            layout.addView(statusLabel);
        }
        section(layout, R.string.local_display);
        LinearLayout monitors = row(layout);
        displaySelector = new Spinner(this);
        displaySelector.setId(R.id.local_display);
        monitors.addView(displaySelector, new LinearLayout.LayoutParams(0, dp(48), 2));
        button(monitors, getString(R.string.apply_output), 1).setOnClickListener(view -> {
            selectOutput(selectedOutputId());
            refreshDisplays();
        });
        if (diagnosticMode) {
            patternButton = panelAction(layout, R.string.hdmi_pattern, this::togglePattern);
            inputTestButton = panelAction(layout, R.string.input_test, () -> {
                if (inputTestPresentation != null) closeInputTest();
                else openInputTest();
            });
            captureButton = panelAction(layout, R.string.enable_capture, this::toggleCapture);
            panelAction(layout, R.string.diagnostic_exit, this::leaveViewer);
        } else {
            scaleButton = panelAction(layout, R.string.settings_display, () -> setScaleMode((scaleMode + 1) % 3));
            scaleButton.setText(getResources().getStringArray(R.array.scale_modes)[scaleMode]);
            section(layout, R.string.remote_resolution_title);
            resolutionPanel = new ResolutionPanel(this, sessions::requestResolutionProbe, sessions::restoreResolutionProbe);
            layout.addView(resolutionPanel);
            resolutionQualification = new ResolutionQualificationControls(this, sessions.adaptiveResolution());
            layout.addView(resolutionQualification);
        }
    }

    private void buildQualityPanel(LinearLayout layout, ViewerSettings options) {
        fpsStatus = label("", 14);
        layout.addView(fpsStatus);
        adaptiveQuality = new ViewerAdaptiveQuality(layout, sessions);
        statsButton = panelAction(layout, R.string.quality_show_diagnostics, () -> {
            expandedStats = !expandedStats;
            advancedStats.setVisibility(expandedStats ? View.VISIBLE : View.GONE);
            statsButton.setText(expandedStats ? R.string.quality_hide_diagnostics : R.string.quality_show_diagnostics);
            renderControlPanel();
        });
        advancedStats = label("", 13);
        advancedStats.setVisibility(View.GONE);
        layout.addView(advancedStats);
        layout.addView(new QualityControls(this, options.quality, options.encodingMode, options.trafficControl,
                sessions::changeQuality, sessions::changeEncodingMode, sessions::changeTrafficPreferences, null));
    }

    private void buildMorePanel(LinearLayout layout, ViewerSettings options) {
        section(layout, R.string.settings_input);
        touchMode.apple = panelAction(layout, R.string.apple_enable, () -> {
            touchMode.toggleApple();
            updateOutput();
        });
        layout.addView(new TrackpadControls(this, options.trackpad, next -> {
            sessions.changeTrackpadSettings(next);
            touchpad.setTrackpadSettings(next);
        }));
        layout.addView(new InputControls(this, options.input, sessions::changeInputSettings));
        section(layout, R.string.settings_diagnostics);
        panelAction(layout, R.string.feedback_title, feedback::show);
    }

    private Button panelAction(LinearLayout layout, int title, Runnable action) {
        Button control = new com.google.android.material.button.MaterialButton(this, null,
                com.google.android.material.R.attr.materialButtonOutlinedStyle);
        control.setText(title);
        control.setAllCaps(false);
        control.setMinHeight(dp(48));
        control.setOnClickListener(view -> action.run());
        layout.addView(control);
        return control;
    }

    private void configureCapture() {
        touchpad.setCaptureListener(hasCapture -> {
            capturedMotion.reset();
            logDiagnostic(LogLevel.DEBUG, "INPUT", "Pointer capture=" + hasCapture);
            updateCaptureButton();
            if (!hasCapture) {
                pressedButtons = 0;
                sessions.input().release();
            }
            if (inputTestPresentation != null) {
                inputTestPresentation.captured(hasCapture);
                status(getString(hasCapture ? R.string.tools_input_captured : R.string.tools_input_uncaptured));
            }
        });
        touchpad.setOnCapturedPointerListener(this::handleCapturedPointer);
    }

    private void section(LinearLayout layout, int title) {
        TextView heading = Ui.text(this, getText(title), com.google.android.material.R.style.TextAppearance_Material3_TitleMedium);
        heading.setPadding(0, dp(12), 0, dp(4));
        layout.addView(heading);
    }

    private void togglePattern() {
        int target = selectedOutputId();
        if (target == PAD) { status(getString(R.string.select_external)); return; }
        if (!selectOutput(target)) return;
        boolean show = !activeOutput().frame.showsPattern();
        activeOutput().frame.setPattern(show);
        updateInputFocus();
        updateOutput();
        status(getString(show ? R.string.hdmi_pattern : R.string.external_test_help));
    }

    private void cropHalf(boolean right) {
        int width = sessions.getFramebufferWidth(), height = sessions.getFramebufferHeight();
        int half = width / 2;
        selectCrop(new Crop(right ? half : 0, 0, right ? width - half : half, height));
    }

    private void selectCrop(Crop crop) {
        if (!sessions.cropRemoteDisplay(crop)) showSwitchNotice(getString(R.string.tools_crop_invalid), true);
    }

    private void showCustomRemoteViewport() {
        if (!sessions.active()) return;
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(dp(16), dp(8), dp(16), dp(8));
        String[] placeholders = {"X（左上角）", "Y（左上角）", "宽度", "高度"};
        String[] current = {"0", "0", Integer.toString(sessions.getFramebufferWidth()),
                Integer.toString(sessions.getFramebufferHeight())};
        EditText[] fields = new EditText[4];
        for (int i = 0; i < fields.length; i++) {
            fields[i] = new EditText(this);
            fields[i].setInputType(InputType.TYPE_CLASS_NUMBER);
            fields[i].setHint(placeholders[i]);
            fields[i].setText(current[i]);
            box.addView(fields[i]);
        }
        new MaterialAlertDialogBuilder(this).setTitle("本地画面区域裁切")
                .setView(box).setPositiveButton("显示此区域", (dialog, which) -> {
                    try {
                        int x = Integer.parseInt(fields[0].getText().toString());
                        int y = Integer.parseInt(fields[1].getText().toString());
                        int w = Integer.parseInt(fields[2].getText().toString());
                        int h = Integer.parseInt(fields[3].getText().toString());
                        selectCrop(new Crop(x, y, w, h));
                    } catch (NumberFormatException error) {
                        showSwitchNotice(getString(R.string.tools_crop_invalid), true);
                    }
                }).setNegativeButton("取消", null).show();
    }

    private boolean controlsFocused() {
        return resumed && hasWindowFocus() && touchpad != null && touchpad.isFocused();
    }

    private void updateInputFocus() {
        if (sessions != null && sessions.attachedTo(this)) {
            boolean visible = resumed && !activeOutput().frame.showsPattern();
            FramePipelineProgress.OutputType type = presentation == null
                    ? FramePipelineProgress.OutputType.PAD : FramePipelineProgress.OutputType.HDMI;
            Display display = activeOutput().frame.getDisplay();
            if (display != null) sessions.setOutputRefreshRate(display.getRefreshRate());
            sessions.setOutputState(type, outputGeneration, visible, outputSwitching);
            sessions.input().focus(controlsFocused() && image.hasFrame() && !activeOutput().frame.showsPattern()
                    && !activeOutput().frame.drawFailed() && !outputSwitching);
        }
    }

    private void requestImmersiveCapture() {
        if (touchpad == null || !immersiveMouse || keyboardVisible || controlOverlay.openOrOpening()
                || !controlsFocused()) return;
        touchpad.post(() -> {
            if (immersiveMouse && !keyboardVisible && !controlOverlay.openOrOpening() && controlsFocused()
                    && (sessions.state() == SessionService.State.CONNECTED || inputTestPresentation != null)
                    && !touchpad.hasPointerCapture()) touchpad.requestPointerCapture();
        });
    }

    private void cancelInput() {
        capturedMotion.reset();
        if (touchpad != null) touchpad.cancelInput();
        if (onscreenKeyboard != null) onscreenKeyboard.releaseModifiers();
        if (sessions != null && sessions.attachedTo(this)) sessions.input().release();
        if (inputTestPresentation != null) inputTestPresentation.button(pressedButtons, false);
        pressedButtons = 0;
    }

    @Override protected void onResume() {
        super.onResume();
        resumed = true;
        if (touchpad != null && !controlOverlay.openOrOpening()) touchpad.requestFocus();
        updateInputFocus();
        if (sessions != null && sessions.attachedTo(this)) sessions.setForeground(true);
        requestImmersiveCapture();
    }

    @Override protected void onPause() {
        resumed = false;
        framePresenter.suspendGpu();
        if (controlOverlay != null) controlOverlay.reset();
        if (surface != null) surface.cancelPending();
        ui.removeCallbacks(hideSwitchNotice);
        if (switchNotice != null) switchNotice.setVisibility(View.GONE);
        if (sessions != null && sessions.attachedTo(this)) {
            sessions.setForeground(false);
            FramePipelineProgress.OutputType type = presentation == null
                    ? FramePipelineProgress.OutputType.PAD : FramePipelineProgress.OutputType.HDMI;
            sessions.setOutputState(type, outputGeneration, false, false);
        }
        cancelInput();
        updateInputFocus();
        if (touchpad != null && touchpad.hasPointerCapture()) touchpad.releasePointerCapture();
        super.onPause();
    }

    @Override public void onWindowFocusChanged(boolean hasFocus) {
        super.onWindowFocusChanged(hasFocus);
        if (controlOverlay != null) controlOverlay.windowFocused(hasFocus);
        if (hasFocus) {
            applyPadImmersive();
            updateInputFocus();
            requestImmersiveCapture();
        } else {
            cancelInput();
            if (sessions != null && sessions.attachedTo(this)) sessions.input().focus(false);
            if (touchpad != null && touchpad.hasPointerCapture()) touchpad.releasePointerCapture();
        }
    }

    private void applyPadImmersive() {
        if (android.os.Build.VERSION.SDK_INT >= 30) {
            android.view.WindowInsetsController controller = getWindow().getInsetsController();
            if (controller != null) {
                controller.hide(WindowInsets.Type.systemBars());
                controller.setSystemBarsBehavior(
                        android.view.WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE);
            }
        } else {
            getWindow().getDecorView().setSystemUiVisibility(
                    View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY | View.SYSTEM_UI_FLAG_FULLSCREEN
                    | View.SYSTEM_UI_FLAG_HIDE_NAVIGATION | View.SYSTEM_UI_FLAG_LAYOUT_STABLE
                    | View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
                    | View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN);
        }
    }

    private void leaveViewer() {
        if (diagnosticMode || !hasCurrentSession()) {
            finish();
            return;
        }
        new MaterialAlertDialogBuilder(this).setTitle(R.string.session_disconnect_title)
                .setNegativeButton(android.R.string.cancel, null)
                .setPositiveButton(R.string.session_disconnect_action, (dialog, which) -> {
                    cancelInput();
                    sessions.disconnect();
                }).show();
    }

    private TextView label(String text, int sp) {
        TextView label = new TextView(this);
        label.setText(text);
        label.setTextSize(sp);
        label.setPadding(dp(4), dp(3), dp(4), dp(3));
        return label;
    }

    private void controlsOpened() {
        if (touchpad.hasPointerCapture()) touchpad.releasePointerCapture();
        cancelInput();
        updateInputFocus();
    }

    private void controlsClosed() {
        touchpad.requestFocus();
        updateInputFocus();
        requestImmersiveCapture();
    }

    private void renderControlPanel() {
        if (diagnosticMode) return;
        if (controlOverlay.shows(Category.DISPLAY)) renderDisplaySelection(sessions.displaySelection());
        onTransportStatus(sessions.transportStatus());
    }

    private void toggleOnscreenKeyboard() {
        if (keyboardVisible) {
            hideOnscreenKeyboard();
            requestImmersiveCapture();
            return;
        }
        if (!hasCurrentSession()) return;
        cancelInput();
        keyboardVisible = true;
        if (touchpad != null && touchpad.hasPointerCapture()) touchpad.releasePointerCapture();
        onscreenKeyboard.setVisibility(View.VISIBLE);
        controlOverlay.close();
        if (touchpad != null) touchpad.requestFocus();
        updateInputFocus();
        controlOverlay.keyboardVisible(true);
        keyboardButton.setText(R.string.tools_keyboard_close);
        logDiagnostic(LogLevel.DEBUG, "INPUT", "87-key onscreen keyboard opened");
    }

    private void hideOnscreenKeyboard() {
        if (!keyboardVisible) return;
        keyboardVisible = false;
        onscreenKeyboard.releaseModifiers();
        onscreenKeyboard.setVisibility(View.GONE);
        controlOverlay.keyboardVisible(false);
        keyboardButton.setText(R.string.tools_keyboard_open);
        logDiagnostic(LogLevel.DEBUG, "INPUT", "87-key onscreen keyboard closed");
    }

    private LinearLayout row(LinearLayout parent) {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(android.view.Gravity.CENTER_VERTICAL);
        parent.addView(row, new LinearLayout.LayoutParams(-1, -2));
        return row;
    }

    private Button button(LinearLayout row, String title, float weight) {
        Button button = new MaterialButton(this, null, com.google.android.material.R.attr.materialButtonOutlinedStyle);
        button.setText(title);
        button.setAllCaps(false);
        row.addView(button, new LinearLayout.LayoutParams(0, -2, weight));
        return button;
    }

    private int dp(float value) {
        return Math.round(value * getResources().getDisplayMetrics().density);
    }

    private void status(String message) {
        statusLabel.setText(message);
    }

    private void logDiagnostic(LogLevel level, String category, String message) {
        var context = sessions.diagnosticContext();
        diagnostics.log(level, category, sessionId == context.sessionId()
                ? context : io.github.externalvnc.common.DiagnosticContext.APP, false, message);
    }

    private void reportFailure(String category, BusinessException failure) {
        LogLevel level = switch (failure.code()) {
            case INTERNAL_ERROR, RENDER_FAILED -> LogLevel.ERROR;
            default -> LogLevel.WARN;
        };
        logDiagnostic(level, category, AppLog.safeFailure(failure));
        status(getString(Ui.failureLabel(failure)));
    }

    private int outputId() {
        return presentation == null ? PAD : presentation.getDisplay().getDisplayId();
    }

    private int selectedOutputId() {
        int index = displaySelector.getSelectedItemPosition() - 1;
        return index < 0 || index >= displays.size() ? PAD : displays.get(index).getDisplayId();
    }

    private void refreshDisplays() {
        displays.clear();
        List<String> labels = new ArrayList<>();
        labels.add(getString(R.string.pad_output));
        int selected = 0;
        int ownDisplay = getWindowManager().getDefaultDisplay().getDisplayId();
        for (Display display : displayManager.getDisplays(DisplayManager.DISPLAY_CATEGORY_PRESENTATION)) {
            if (!display.isValid() || display.getDisplayId() == ownDisplay) continue;
            displays.add(display);
            labels.add(display.getName() + " · #" + display.getDisplayId());
            if (outputId() == display.getDisplayId()) selected = displays.size();
        }
        displaySelector.setAdapter(new ArrayAdapter<>(this,
                android.R.layout.simple_spinner_dropdown_item, labels));
        displaySelector.setSelection(selected);
    }

    private DesktopOutput activeOutput() { return presentation == null ? padOutput : presentation.output; }

    private boolean selectOutput(int id) {
        if (id == PAD) {
            boolean wasExternal = presentation != null || inputTestPresentation != null;
            if (wasExternal) {
                outputGeneration++;
                outputSwitching = true;
            }
            closeInputTest();
            closePresentation();
            updateOutput();
            if (wasExternal) finishOutputSwitch(outputGeneration);
            return true;
        }
        if (id == outputId()) return true;
        Display display = null;
        for (Display candidate : displays) {
            if (candidate.getDisplayId() == id && candidate.isValid()) display = candidate;
        }
        if (display == null) {
            reportFailure("DISPLAY", new BusinessException(Code.DISPLAY_FAILED));
            return false;
        }
        outputSwitching = true;
        updateInputFocus();
        final ExternalPresentation next;
        try {
            next = new ExternalPresentation(this, display, image, this::showDrawingFailure, this::logDrawnFrame, this::nativeSurfaceChanged);
            next.show();
        } catch (RuntimeException error) {
            outputSwitching = false;
            updateInputFocus();
            reportFailure("DISPLAY", new BusinessException(Code.DISPLAY_FAILED, error));
            return false;
        }
        // Only replace a working output after Android accepted the new window.
        closeInputTest();
        closePresentation();
        presentation = next;
        outputGeneration++;
        next.setOnDismissListener(dialog -> {
            if (presentation == next && !isDestroyed()) returnToPad();
        });
        updateOutput();
        finishOutputSwitch(outputGeneration);
        refreshDisplays();
        logDiagnostic(LogLevel.INFO, "DISPLAY", "Selected external display #" + id);
        return true;
    }

    private void finishOutputSwitch(long expectedGeneration) {
        ui.post(() -> {
            if (isDestroyed() || outputGeneration != expectedGeneration) return;
            outputSwitching = false;
            updateInputFocus();
        });
    }

    private void showDrawingFailure(BusinessException error) {
        if (presentation != null) returnToPad();
        controlOverlay.open();
        reportFailure("RENDER", error);
        prepareImageRecovery();
        if (!sessions.recoverFrame()) status(getString(R.string.session_local_recovery_limit));
    }

    private void returnToPad() {
        outputGeneration++;
        outputSwitching = true;
        closePresentation();
        updateOutput();
        finishOutputSwitch(outputGeneration);
        refreshDisplays();
        status(getString(R.string.output_removed));
    }

    private void updateOutput() {
        cancelInput();
        boolean pad = presentation == null && inputTestPresentation == null;
        padOutput.setVisibility(pad ? View.VISIBLE : View.GONE);
        touchMode.apply(touchpad, pad);
        if (patternButton != null)
            patternButton.setText(activeOutput().frame.showsPattern() ? R.string.close_pattern : R.string.hdmi_pattern);
        activeOutput().frame.requireOutputProof();
        activeOutput().redraw();
        updateInputFocus();
    }

    private void setScaleMode(int mode) {
        cancelInput();
        scaleMode = mode;
        image.scaleMode = mode;
        scaleButton.setText(getResources().getStringArray(R.array.scale_modes)[mode]);
        activeOutput().redraw();
    }

    /** Independent input pipeline test; no VNC server, host, or password required. */
    private void openInputTest() {
        if (sessions.active()) { status(getString(R.string.input_test_offline)); return; }
        int id = selectedOutputId();
        Display target = id == PAD ? null : displayManager.getDisplay(id);
        if (target == null) { status(getString(R.string.select_external)); return; }
        try {
            InputTestPresentation next = new InputTestPresentation(this, target);
            next.show();
            closeInputTest();
            closePresentation();
            inputTestPresentation = next;
            next.setOnDismissListener(dialog -> {
                if (inputTestPresentation == next && !isDestroyed()) {
                    closeInputTest();
                    refreshDisplays();
                }
            });
            updateOutput();
            controlOverlay.close();
            inputTestButton.setText(R.string.input_test_exit);
            status(getString(R.string.input_test_active));
            // Keep keyboard focus in the primary Activity, not on the Presentation.
            touchpad.post(touchpad::requestFocus);
        } catch (RuntimeException error) {
            reportFailure("DISPLAY", new BusinessException(Code.DISPLAY_FAILED, error));
        }
    }

    private void closeInputTest() {
        if (inputTestPresentation == null) return;
        if (touchpad != null && touchpad.hasPointerCapture()) touchpad.releasePointerCapture();
        InputTestPresentation old = inputTestPresentation;
        inputTestPresentation = null;
        old.dismiss();
        updateOutput();
        inputTestButton.setText(R.string.input_test);
        status(getString(R.string.input_test_done));
    }

    @Override public void onState(SessionService.State state) {
        if (state == SessionService.State.CONNECTED && hasCurrentSession()) {
            image.message = getString(restoring ? R.string.session_recovering : R.string.session_waiting);
            activeOutput().redraw();
            onDisplaysChanged();
            status(getString(R.string.connected_desktop, sessions.desktop(),
                    sessions.getFramebufferWidth(), sessions.getFramebufferHeight()));
            updateInputFocus();
            return;
        }
        cancelInput();
        ui.removeCallbacks(hideSwitchNotice);
        switchNotice.setVisibility(View.GONE);
        lastDisplaySelection = sessions.displaySelection();
        if (hasCurrentSession()) {
            updateInputFocus();
            return;
        }
        hideOnscreenKeyboard();
        image.clear();
        if (state == SessionService.State.FAILED && sessions.id() == sessionId)
            setResult(RESULT_CONNECTION_LOST, new Intent().putExtra(EXTRA_SESSION_ID, sessionId));
        finish();
    }

    private void nativeSurfaceChanged() {
        DesktopOutput target = activeOutput();
        if (target != null) target.frame.requireOutputProof();
        framePresenter.nativeSurfaceChanged(this, isDestroyed());
    }

    @Override public void onFrame(SessionService.Frame frame) {
        framePresenter.present(frame);
    }

    @Override public boolean prepareNativeFrame(SessionService.Frame frame, long revision,
                                                java.util.concurrent.Executor worker,
                                                java.util.function.BooleanSupplier current,
                                                java.util.function.Consumer<io.github.externalvnc.service.NativePostResult> done) {
        return framePresenter.prepareNative(frame, revision, worker, current, done);
    }

    @Override public boolean nativeWorkerReady(long revision) {
        return framePresenter.nativeWorkerReady(revision);
    }

    @Override public boolean nativeContinuationReady(long revision) {
        return framePresenter.nativeContinuationReady(revision);
    }

    @Override public io.github.externalvnc.common.PresentationContinuation onNativeFrameContinuation(
            SessionService.Frame frame, long revision, java.util.function.BooleanSupplier current) {
        return framePresenter.continueWorker(frame, revision, current);
    }

    @Override public long onNativeFrameWorker(SessionService.Frame frame, long revision,
                                             java.util.function.BooleanSupplier current) {
        return framePresenter.presentWorker(frame, revision, current);
    }

    @Override public void onNativeFrameStatus(SessionService.Frame frame, long revision, long atNs) {
        framePresenter.workerStatus(frame, revision);
    }

    @Override public void onRenderRecovery() {
        prepareImageRecovery();
        status(getString(R.string.session_local_recovery));
    }

    @Override public void onLocalRedrawRequested(boolean rebindOutput) {
        if (diagnosticMode || isDestroyed() || !sessions.attachedTo(this)) return;
        activeOutput().frame.retryDrawing();
        if (rebindOutput && !framePresenter.rebuildNativeOutput() && presentation != null) {
            int externalId = outputId();
            if (externalId != PAD) {
                refreshDisplays();
                selectOutput(externalId);
            }
        }
        activeOutput().redraw();
        updateInputFocus();
    }

    private void prepareImageRecovery() {
        image.rebuildOnNextSeed = true;
        lastDrawLogMs = 0;
        activeOutput().frame.retryDrawing();
    }

    private void logDrawnFrame(RemoteFrameView view, long sequence) {
        if (!resumed || activeOutput().frame != view || !sessions.attachedTo(this)) return;
        sessions.frameDrawn(image.frameEpoch, image.frameGeneration, sequence,
                view.lastDrawDurationNs(), image.decodedAtNs, sessions.outputRevision());
        if (!diagnostics.level().includes(LogLevel.DEBUG)) return;
        long now = SystemClock.uptimeMillis();
        if (lastDrawLogMs != 0 && now - lastDrawLogMs < 2000) return;
        lastDrawLogMs = now;
        logDiagnostic(LogLevel.DEBUG, "RENDER", "Frame drawn=" + sequence);
    }

    @Override public void onFrameRefreshState(FrameRefreshState state) {
        if (image.updateRefreshState(state)) updateOverlay(sessions.transportStatus());
    }

    private void updateOverlay(SessionService.TransportStatus info) {
        FrameRecoveryStatus recovery = info.recovery();
        boolean silentProbe = recovery != null
                && recovery.healthState() == FrameHealthState.SUSPECTED
                && !recovery.manual();
        String message = switch (sessions.state()) {
            case RECONNECT_WAIT -> getString(R.string.session_retry_wait, info.retryAttempt() + 1,
                    SessionService.MAX_RETRIES, info.retrySeconds());
            case RECONNECTING -> getString(R.string.session_retry_running, info.retryAttempt(), SessionService.MAX_RETRIES);
            case FAILED -> sessions.failure() == null ? null : getString(Ui.failureLabel(sessions.failure()));
            case CONNECTED -> {
                if (info.inputCongested()) yield getString(R.string.error_input_backlog);
                if (recovery != null && recovery.exhausted()) yield getString(R.string.frame_overlay_exhausted);
                if (recovery != null && recovery.recovering() && !silentProbe) {
                    yield switch (recovery.activeLevel()) {
                        case L1_LOCAL_REDRAW, L2_LOCAL_SNAPSHOT -> getString(R.string.frame_overlay_local_recovery);
                        case L3_REMOTE_REFRESH -> getString(info.serverPush() && !recovery.manual()
                                ? R.string.frame_overlay_remote_resubscribe : R.string.session_waiting_refresh);
                        case L4_RECONNECT_TRANSPORT, L5_ENCODING_FALLBACK ->
                                getString(R.string.frame_overlay_reconnecting);
                        case NONE -> getString(R.string.frame_overlay_waiting_frame);
                    };
                }
                if (info.health() == ConnectionHealth.SLOW) yield getString(R.string.session_slow);
                if (image.frameStalled) yield getString(R.string.session_frame_stalled);
                if (info.sync() == FrameSyncState.DESYNCED) yield getString(R.string.session_local_recovery);
                if (info.sync() == FrameSyncState.WAITING_SEED) yield getString(R.string.session_waiting);
                if (info.awaitingRefresh() && !silentProbe) yield getString(R.string.session_waiting_refresh);
                yield null;
            }
            default -> null;
        };
        if (message != null && image.hasFrame() && (sessions.state() != SessionService.State.CONNECTED
                || info.sync() != FrameSyncState.SYNCED)) {
            message = getString(R.string.session_stale_overlay, message);
        }
        if (!Objects.equals(image.overlay, message)) {
            image.overlay = message;
            activeOutput().redraw();
        }
    }

    private void renderOperationStatus() {
        var state = sessions.state();
        boolean retrying = state == SessionService.State.RECONNECT_WAIT || state == SessionService.State.RECONNECTING;
        refreshButton.setEnabled(state == SessionService.State.CONNECTED);
        exitButton.setText(retrying ? R.string.session_cancel_retry : R.string.disconnect);
        retryButton.setEnabled(sessions.canRetry());
        if (retrying || state == SessionService.State.FAILED) {
            String message = image.overlay;
            if (sessions.failure() != null && retrying) {
                message = getString(R.string.session_retry_reason, message == null ? "" : message,
                        getString(Ui.failureLabel(sessions.failure())));
            }
            status(message);
        }
        endpoint.setText(sessions.endpointFamily() == null ? "" : getString(R.string.session_endpoint,
                getString(Ui.connectionLabel(sessions.connectionMode())), getString(Ui.endpointLabel(sessions.endpointFamily()))));
    }

    @Override public void onTransportStatus(SessionService.TransportStatus info) {
        if (diagnosticMode || controlOverlay == null || !sessions.attachedTo(this)) return;
        serverPush = info.serverPush();
        if (info.targetFps() > 0) targetFps = info.targetFps();
        updateOverlay(info);
        if (controlOverlay.shows(Category.OPERATE)) renderOperationStatus();
        if (controlOverlay.shows(Category.DISPLAY)) {
            resolutionPanel.render(sessions.resolutionEvidence());
            resolutionQualification.render();
        }
        if (!controlOverlay.shows(Category.QUALITY)) return;
        ViewerSettings currentSettings = sessions.viewerSettings();
        QualitySettings configured = currentSettings.quality;
        EncodingMode configuredEncoding = currentSettings.encodingMode;
        EncodingCapabilities caps = info.encoding();
        EncodingStatistics encStats = info.encodingStats();
        FrameRecoveryStatus recovery = info.recovery();
        FramePipelineProgress.Snapshot pipeline = info.pipeline();
        StringBuilder text = new StringBuilder(getString(R.string.quality_presentation_limit, sessions.presentationLimit()));
        text.append('\n').append(serverPush ? getText(R.string.quality_server_push)
                : getString(R.string.quality_request_fps_value, sessions.requestFps()));
        var resolution = sessions.remoteResolution();
        int resolutionStatus = switch (resolution.phase()) {
            case QUEUED, SENDING, WAITING_GEOMETRY, WAITING_BASELINE -> R.string.remote_resolution_pending;
            case REJECTED -> R.string.remote_resolution_rejected;
            case UNCONFIRMED -> R.string.remote_resolution_unconfirmed;
            default -> 0;
        };
        if (resolutionStatus != 0) text.append('\n').append(getText(resolutionStatus));

        if (recovery != null) {
            if (recovery.healthReason() == io.github.externalvnc.common.FrameHealthReason.MANUAL_RECONNECT_REQUIRED) {
                text.append('\n').append(getText(R.string.session_refresh_reconnect_manually));
            }
            text.append('\n').append(getString(R.string.frame_sidebar_health,
                    getString(frameHealthLabel(recovery.healthState()))));
            if (recovery.recovering() || recovery.exhausted() || recovery.totalRecoveries() > 0) {
                FrameRecoveryLevel shownLevel = recovery.activeLevel() != FrameRecoveryLevel.NONE
                        ? recovery.activeLevel() : recovery.lastLevel();
                text.append('\n').append(getString(R.string.frame_sidebar_recovery,
                        getString(frameRecoveryLevelLabel(shownLevel)),
                        getString(frameRecoveryResultLabel(recovery.lastResult()))));
            }
        }

        if (caps != null && caps.fallbackCount() > 0 && caps.fallbackReason() != EncodingCapabilities.FallbackReason.NONE) {
            text.append('\n').append(getString(R.string.encoding_sidebar_policy_fallback,
                    getString(QualityControls.encodingLabel(caps.configuredMode())),
                    getString(QualityControls.encodingLabel(caps.effectiveMode())),
                    getString(fallbackReasonLabel(caps.fallbackReason()))));
        } else {
            EncodingMode shownMode = caps != null ? caps.configuredMode() : configuredEncoding;
            text.append('\n').append(getString(R.string.encoding_sidebar_policy,
                    getString(QualityControls.encodingLabel(shownMode))));
        }

        if (caps != null && !caps.policyConfirmed()) {
            text.append('\n').append(getText(R.string.encoding_policy_unconfirmed));
        }

        String observedText = caps != null && !caps.observedNames().isEmpty()
                ? String.join(" / ", caps.observedNames())
                : getString(R.string.encoding_unobserved);
        text.append('\n').append(getString(R.string.encoding_sidebar_observed, observedText));

        SessionMetrics.Sample sample = info.sample();
        io.github.externalvnc.common.TrafficEstimate traffic = info.traffic();
        io.github.externalvnc.common.TrafficControlStatus tc = info.trafficControl();
        text.append('\n').append(getString(R.string.quality_metrics_fps, number(sample == null ? -1 : sample.receiveFps()),
                number(sample == null ? -1 : sample.applyFps()), number(sample == null ? -1 : sample.drawFps())));
        text.append('\n').append(getString(R.string.quality_metrics_mbps, number(sample == null ? -1 : sample.rxMbps()),
                number(sample == null ? -1 : sample.txMbps())));
        text.append('\n').append(getString(R.string.traffic_sidebar_estimate, formatTrafficPerMin(traffic)));

        if (serverPush && tc != null) text.append('\n').append(QualityControls.applePushLabel(this, tc.applePush()));
        adaptiveQuality.render(text, configured.mode(), tc);
        if (tc != null) {
            if (tc.softBudgetExceededUnreachable() && tc.softBudgetMbPerMin() > 0.0) {
                text.append('\n').append(getString(R.string.traffic_sidebar_budget_unreachable,
                        tc.softBudgetMbPerMin()));
            }
            var action = tc.lastAction();
            if (action.isActionable() && action.kind() != io.github.externalvnc.common.TrafficAction.Kind.SOFT_BUDGET_UNREACHABLE) {
                if (action.result() == io.github.externalvnc.common.TrafficAction.Result.PENDING) {
                    text.append('\n').append(getText(R.string.traffic_sidebar_action_pending));
                } else if (action.result() == io.github.externalvnc.common.TrafficAction.Result.VERIFYING) {
                    text.append('\n').append(getText(R.string.traffic_sidebar_action_verifying));
                } else if (action.result() == io.github.externalvnc.common.TrafficAction.Result.EFFECTIVE) {
                    text.append('\n').append(getString(R.string.traffic_sidebar_action_effective, action.kind().name()));
                } else if (action.result() == io.github.externalvnc.common.TrafficAction.Result.ROLLED_BACK) {
                    text.append('\n').append(getString(R.string.traffic_sidebar_action_rolled_back, action.kind().name()));
                } else if (action.result() == io.github.externalvnc.common.TrafficAction.Result.UNCONFIRMED) {
                    text.append(' ').append(getText(R.string.encoding_policy_unconfirmed));
                } else if (action.result() == io.github.externalvnc.common.TrafficAction.Result.UNSUPPORTED) {
                    text.append('\n').append(getString(R.string.traffic_sidebar_action_unsupported, action.kind().name()));
                }
            }
        }

        String ratioText = encStats == null || Double.isNaN(encStats.overallCompressionRatio())
                ? getString(R.string.quality_unknown)
                : getString(R.string.encoding_ratio_value, encStats.overallCompressionRatio());
        long decodeP95 = encStats != null && encStats.overallDecodeP95Ms() >= 0
                ? encStats.overallDecodeP95Ms()
                : (sample == null ? -1 : sample.decodeP95Ms());
        text.append('\n').append(getString(R.string.encoding_sidebar_compression, ratioText, latency(decodeP95)));

        if (image.hasFrame() || sessions.getFramebufferWidth() > 0) {
            int width = sessions.getFramebufferWidth(), height = sessions.getFramebufferHeight();
            if (image.hasFrame() && (width == 0 || height == 0)) {
                width = image.width();
                height = image.height();
            }
            text.append('\n').append(getString(R.string.encoding_sidebar_base_format, width, height,
                    getString(info.fastColor() ? R.string.quality_color_565 : R.string.quality_color_888)));
        }
        if ((caps != null && caps.observedArdThousands())
                || (encStats != null && encStats.observedArdThousands())) {
            text.append('\n').append(getText(R.string.encoding_sidebar_ard_rgb555));
        }
        if ((caps != null && caps.observedArdMvs())
                || (encStats != null && encStats.observedArdMvs())) {
            io.github.externalvnc.common.MvsStats mvs = encStats == null ? null : encStats.mvs();
            long mvsP95 = mvs != null ? mvs.decodeP95Ms() : -1;
            String hitRate = mvs == null || Double.isNaN(mvs.renderCacheHitRate())
                    ? getString(R.string.quality_unknown)
                    : getString(R.string.encoding_percent_value, mvs.renderCacheHitRate() * 100.0);
            text.append('\n').append(getString(R.string.encoding_sidebar_ard_mvs,
                    latency(mvsP95), hitRate));
        }
        if (configured.fastColor() != info.fastColor()) text.append('\n').append(getText(R.string.quality_color_pending));
        if (caps != null && configuredEncoding != caps.configuredMode())
            text.append('\n').append(getText(R.string.encoding_pending));
        if (info.health() == ConnectionHealth.IDLE && info.sync() == FrameSyncState.SYNCED)
            text.append('\n').append(getText(R.string.quality_idle));
        if (info.degraded())
            text.append('\n').append(getText(R.string.quality_degraded));
        int reason = switch (info.lastAdjustment()) {
            case NONE -> 0;
            case USER_CHANGED -> R.string.quality_reason_user;
            case INPUT_BACKLOG -> R.string.quality_reason_input;
            case LOCAL_RENDER_PRESSURE -> R.string.quality_reason_render;
            case RECEIVE_DECODE_PRESSURE -> R.string.quality_reason_decode;
            case RECOVERY_PROBE -> R.string.quality_reason_probe;
            case PROBE_REVERTED -> R.string.quality_reason_reverted;
        };
        if (reason != 0) text.append('\n').append(getString(R.string.quality_recent_change, getText(reason),
                info.previousFps(), targetFps));
        fpsStatus.setText(text);
        if (expandedStats) {
            StringBuilder diag = new StringBuilder();
            diag.append(sample == null ? getString(R.string.quality_unknown)
                    : getString(R.string.quality_diagnostics,
                    latency(sample.firstByteP90Ms()), latency(sample.decodeP90Ms()), latency(sample.applyP90Ms()),
                    sample.renderDepth(), sample.renderAgeMs(), sample.collapsedFrames(), sample.fullRequests(),
                    sample.inputDepth(), sample.inputAgeMs(), latency(sample.inputWaitP95Ms()), latency(sample.sendP90Ms())));
            ViewerPerformanceDiagnostics.append(this, diag, sessions.framePerformance(), sample);
            if (info.progress() != null) {
                var progress = info.progress();
                diag.append('\n').append(getString(R.string.quality_progress, latency(progress.readAgeMs()),
                        latency(progress.protocolAgeMs()), latency(progress.pixelAgeMs()),
                        latency(progress.messageAgeMs()), latency(progress.writeBlockedMs())));
            }
            if (traffic != null) {
                diag.append("\n\n").append(getString(R.string.traffic_diag_header));
                diag.append('\n').append(getString(R.string.traffic_diag_body,
                        number(traffic.rxMbps() < 0 ? -1f : (float) traffic.rxMbps()),
                        number(traffic.txMbps() < 0 ? -1f : (float) traffic.txMbps()),
                        formatTrafficPerMin(traffic),
                        formatTrafficPerHour(traffic),
                        formatDecimalTrafficBytes(traffic.sessionRxBytes()),
                        formatDecimalTrafficBytes(traffic.sessionTxBytes()),
                        formatDecimalTrafficBytes(traffic.sessionTotalBytes())));
            }
            if (tc != null) {
                var pr = tc.pressure();
                var ds = tc.displayScope();
                String areaReduction = ds.serverReducedArea()
                        ? getString(R.string.encoding_percent_value, ds.areaReductionPercent())
                        : "0%";
                io.github.externalvnc.common.RectangleProgress.Snapshot rect =
                        pipeline == null ? null : pipeline.rectangle();
                String rectText;
                if (rect != null && rect.active()) {
                    String totalStr = rect.payloadTotalBytes() >= 0L
                            ? formatDecimalTrafficBytes(rect.payloadTotalBytes())
                            : getString(R.string.quality_unknown);
                    String etaStr = rect.estimatedRemainingMs() >= 0L
                            ? latency(rect.estimatedRemainingMs())
                            : getString(R.string.quality_unknown);
                    rectText = getString(R.string.traffic_diag_rect_active,
                            EncodingCapabilities.encodingName(rect.encodingId()),
                            rect.width(), rect.height(),
                            formatDecimalTrafficBytes(rect.payloadConsumedBytes()),
                            totalStr, etaStr);
                } else {
                    rectText = getString(R.string.traffic_diag_rect_idle);
                }
                diag.append("\n\n").append(getString(R.string.traffic_diag_control_header));
                diag.append('\n').append(getString(R.string.traffic_diag_control_body,
                        tc.state().name(),
                        getString(pressureTypeLabel(pr.type())),
                        getString(pressureLevelLabel(pr.level())),
                        pr.primaryReason().name(),
                        tc.applePush().mode().name() + "/" + tc.applePush().phase().name(),
                        ds.mode().name(),
                        areaReduction,
                        tc.lastAction().kind().name(),
                        tc.lastAction().result().name(),
                        rectText));
            }
            if (recovery != null || pipeline != null) {
                FrameRecoveryStatus r = recovery == null ? FrameRecoveryStatus.initial() : recovery;
                String pixelAge = formatAge(pipeline == null ? -1L : pipeline.ageMs(pipeline.lastActualPixelChangeNs()));
                String outName = pipeline == null || pipeline.outputType() == null ? "PAD" : pipeline.outputType().name();
                long outGen = pipeline == null ? 0L : pipeline.outputGeneration();
                long pubSeq = pipeline == null ? 0L : pipeline.publishedSequence();
                long enqSeq = pipeline == null ? 0L : pipeline.enqueuedSequence();
                long appSeq = pipeline == null ? 0L : pipeline.appliedSequence();
                long drwSeq = pipeline == null ? 0L : pipeline.drawnSequence();
                FrameRecoveryLevel shownLevel = r.activeLevel() != FrameRecoveryLevel.NONE
                        ? r.activeLevel() : r.lastLevel();
                diag.append("\n\n").append(getString(R.string.frame_diag_pipeline_header));
                diag.append('\n').append(getString(R.string.frame_diag_pipeline_body,
                        getString(frameHealthLabel(r.healthState())),
                        r.healthReason().name(),
                        pixelAge,
                        outName,
                        outGen,
                        pubSeq,
                        enqSeq,
                        appSeq,
                        drwSeq,
                        getString(frameRecoveryLevelLabel(shownLevel)),
                        r.attemptInLevel(),
                        getString(frameRecoveryResultLabel(r.lastResult())),
                        r.totalRecoveries()));
            }
            if (encStats != null || caps != null) {
                diag.append("\n\n").append(getString(R.string.encoding_diag_header));
                if (caps != null && !caps.advertisedPixelEncodings().isEmpty()) {
                    List<String> advertisedNames = new ArrayList<>();
                    for (int id : caps.advertisedPixelEncodings()) {
                        advertisedNames.add(EncodingCapabilities.encodingName(id));
                    }
                    diag.append('\n').append(getString(R.string.encoding_diag_advertised,
                            String.join(" > ", advertisedNames)));
                }
                if (encStats != null) {
                    diag.append('\n').append(getString(R.string.encoding_diag_totals,
                            formatBytes(encStats.totalRfbRxBytes()),
                            formatBytes(encStats.totalRfbTxBytes()),
                            number(encStats.averageRxMbps()),
                            number(encStats.peakRxMbps()),
                            encStats.fallbackCount()));
                    if (encStats.entries().isEmpty()) {
                        diag.append('\n').append(getString(R.string.encoding_unobserved));
                    } else {
                        for (EncodingStatistics.Entry entry : encStats.entries()) {
                            String entryRatio = Double.isNaN(entry.compressionRatio())
                                    ? getString(R.string.quality_unknown)
                                    : getString(R.string.encoding_ratio_value, entry.compressionRatio());
                            diag.append('\n').append(getString(R.string.encoding_diag_row,
                                    entry.name(),
                                    Math.round(entry.byteShare() * 100.0),
                                    Math.round(entry.pixelShare() * 100.0),
                                    latency(entry.decodeP95Ms()),
                                    entry.rectangleCount(),
                                    entryRatio));
                        }
                    }
                    io.github.externalvnc.common.MvsStats mvs = encStats.mvs();
                    if (mvs != null && mvs.hasActivity()) {
                        String hitRate = Double.isNaN(mvs.renderCacheHitRate())
                                ? getString(R.string.quality_unknown)
                                : getString(R.string.encoding_percent_value, mvs.renderCacheHitRate() * 100.0);
                        diag.append("\n\n").append(getString(R.string.encoding_diag_mvs_header));
                        diag.append('\n').append(getString(R.string.encoding_diag_mvs_body,
                                mvs.phase(), mvs.quantGeneration(), mvs.baselineSlabCount(),
                                mvs.fullUpdates(), mvs.partialUpdates(), mvs.quantUpdates(),
                                mvs.decodedTiles(), mvs.changedTiles(), mvs.dctTiles(),
                                mvs.cacheRefs(), mvs.populatedCacheSlots(), hitRate,
                                mvs.renderCacheHits(), mvs.renderCacheMisses(),
                                mvs.invalidCacheRefs(), mvs.baselineMissing(),
                                formatBytes(mvs.estimatedMemoryBytes()),
                                latency(mvs.decodeP50Ms()), latency(mvs.decodeP95Ms())));
                    }
                }
            }
            advancedStats.setText(diag);
        }
    }

    private int pressureTypeLabel(io.github.externalvnc.common.TrafficPressure.Type type) {
        return switch (type) {
            case NONE -> R.string.traffic_pressure_none;
            case NETWORK_PRESSURE -> R.string.traffic_pressure_network;
            case DECODER_PRESSURE -> R.string.traffic_pressure_decoder;
            case RENDER_PRESSURE -> R.string.traffic_pressure_render;
            case INPUT_PRESSURE -> R.string.traffic_pressure_input;
            case MIXED_PRESSURE -> R.string.traffic_pressure_mixed;
            case UNKNOWN -> R.string.traffic_pressure_unknown;
        };
    }

    private int pressureLevelLabel(io.github.externalvnc.common.TrafficPressure.Level level) {
        return switch (level) {
            case NORMAL -> R.string.traffic_level_normal;
            case LIGHT -> R.string.traffic_level_light;
            case MODERATE -> R.string.traffic_level_moderate;
            case SEVERE -> R.string.traffic_level_severe;
            case CRITICAL -> R.string.traffic_level_critical;
        };
    }

    private int frameHealthLabel(FrameHealthState state) {
        return switch (state) {
            case WAITING_SEED -> R.string.frame_health_waiting_seed;
            case CURRENT -> R.string.frame_health_current;
            case IDLE -> R.string.frame_health_idle;
            case SUSPECTED -> R.string.frame_health_suspected;
            case RECEIVE_STALLED -> R.string.frame_health_receive_stalled;
            case DECODE_SLOW -> R.string.frame_health_decode_slow;
            case PUBLISH_STALLED -> R.string.frame_health_publish_stalled;
            case APPLY_STALLED -> R.string.frame_health_apply_stalled;
            case DRAW_STALLED -> R.string.frame_health_draw_stalled;
            case RECOVERING -> R.string.frame_health_recovering;
            case RECOVERY_EXHAUSTED -> R.string.frame_health_exhausted;
            case SUSPENDED -> R.string.frame_health_suspended;
        };
    }

    private int frameRecoveryLevelLabel(FrameRecoveryLevel level) {
        return switch (level) {
            case NONE -> R.string.frame_recovery_level_none;
            case L1_LOCAL_REDRAW -> R.string.frame_recovery_level_l1;
            case L2_LOCAL_SNAPSHOT -> R.string.frame_recovery_level_l2;
            case L3_REMOTE_REFRESH -> R.string.frame_recovery_level_l3;
            case L4_RECONNECT_TRANSPORT -> R.string.frame_recovery_level_l4;
            case L5_ENCODING_FALLBACK -> R.string.frame_recovery_level_l5;
        };
    }

    private int frameRecoveryResultLabel(FrameRecoveryStatus.Result result) {
        return switch (result) {
            case NONE -> R.string.frame_recovery_result_none;
            case SUCCEEDED -> R.string.frame_recovery_result_succeeded;
            case TIMED_OUT -> R.string.frame_recovery_result_timed_out;
            case FAILED -> R.string.frame_recovery_result_failed;
            case EXHAUSTED -> R.string.frame_recovery_result_exhausted;
            case CANCELLED -> R.string.frame_recovery_result_cancelled;
        };
    }

    private String formatAge(long ageMs) {
        if (ageMs < 0L) return getString(R.string.quality_unknown);
        if (ageMs < 1000L) return getString(R.string.frame_age_ms, ageMs);
        return getString(R.string.frame_age_seconds, ageMs / 1000L);
    }

    private String formatTrafficPerMin(io.github.externalvnc.common.TrafficEstimate traffic) {
        if (traffic == null || traffic.state() == io.github.externalvnc.common.TrafficEstimate.State.PAUSED) {
            return getString(R.string.traffic_paused);
        }
        if (traffic.state() == io.github.externalvnc.common.TrafficEstimate.State.COLLECTING
                || traffic.estimatedMbPerMin() < 0.0) {
            return getString(R.string.traffic_collecting);
        }
        if (traffic.isConfirmedZero()) return getString(R.string.traffic_zero_kb_min);
        if (traffic.isSubKilobytePerMin()) return getString(R.string.traffic_sub_kb_min);
        double mbPerMin = traffic.estimatedMbPerMin();
        if (mbPerMin < 1.0) {
            long kbPerMin = Math.max(1L, Math.round(mbPerMin * 1000.0));
            return getString(R.string.traffic_kb_min, kbPerMin);
        }
        return getString(R.string.traffic_mb_min, mbPerMin);
    }

    private String formatTrafficPerHour(io.github.externalvnc.common.TrafficEstimate traffic) {
        if (traffic == null || traffic.state() == io.github.externalvnc.common.TrafficEstimate.State.PAUSED) {
            return getString(R.string.traffic_paused);
        }
        if (!traffic.isValidSample()) return getString(R.string.traffic_collecting);
        double mbPerHour = traffic.estimatedMbPerHour();
        if (mbPerHour >= 1000.0) {
            return getString(R.string.traffic_gb_hour, mbPerHour / 1000.0);
        }
        return getString(R.string.traffic_mb_hour, mbPerHour);
    }

    private static String formatDecimalTrafficBytes(long bytes) {
        if (bytes < 1_000L) return bytes + " B";
        if (bytes < 1_000_000L) return String.format(Locale.ROOT, "%.1f KB", bytes / 1_000.0);
        if (bytes < 1_000_000_000L) return String.format(Locale.ROOT, "%.2f MB", bytes / 1_000_000.0);
        return String.format(Locale.ROOT, "%.2f GB", bytes / 1_000_000_000.0);
    }

    private int fallbackReasonLabel(EncodingCapabilities.FallbackReason reason) {
        return switch (reason) {
            case UNKNOWN_ENCODING -> R.string.encoding_fallback_unknown;
            case UNADVERTISED_ENCODING -> R.string.encoding_fallback_unadvertised;
            case FIRST_FRAME_TIMEOUT -> R.string.encoding_fallback_timeout;
            case SERVER_REJECTED -> R.string.encoding_fallback_rejected;
            case DECODE_ERROR, NONE -> R.string.encoding_fallback_decode;
        };
    }

    private static String formatBytes(long bytes) {
        if (bytes < 1024) return bytes + " B";
        if (bytes < 1024L * 1024L) return String.format(Locale.ROOT, "%.1f KiB", bytes / 1024.0);
        return String.format(Locale.ROOT, "%.2f MiB", bytes / (1024.0 * 1024.0));
    }

    private String number(float value) {
        return value < 0 ? getString(R.string.quality_unknown)
                : getString(R.string.quality_decimal, value);
    }

    private String latency(long value) {
        return value < 0 ? getString(R.string.quality_unknown) : Long.toString(value);
    }

    @Override public void onCursor(int x, int y) {
        image.cursorX = x;
        image.cursorY = y;
        activeOutput().cursor.invalidate();
    }

    @Override public void onDisplaysChanged() {
        if (controlOverlay.shows(Category.DISPLAY)) renderDisplaySelection(sessions.displaySelection());
    }

    @Override public void onDisplaySelectionChanged(DisplaySelection selection) {
        DisplaySelection previous = lastDisplaySelection;
        lastDisplaySelection = selection;
        applyDisplayCrop(selection.crop());
        if (controlOverlay.shows(Category.DISPLAY)) renderDisplaySelection(selection);
        if (previous != null) announceDisplaySelection(previous, selection);
    }

    private void applyDisplayCrop(Crop crop) {
        int x = crop == null ? 0 : crop.x(), y = crop == null ? 0 : crop.y();
        int w = crop == null ? 0 : crop.width(), h = crop == null ? 0 : crop.height();
        if (image.cropX != x || image.cropY != y || image.cropWidth != w || image.cropHeight != h) {
            cancelInput();
            image.cropX = x;
            image.cropY = y;
            image.cropWidth = w;
            image.cropHeight = h;
            activeOutput().redraw();
        }
    }

    private void renderDisplaySelection(DisplaySelection selection) {
        remoteDisplaySummary.setText(displaySummary(selection));
        if (Objects.equals(renderedDisplays, selection.screens()) && remoteDisplayList.getTag() instanceof Boolean mode
                && mode == selection.serverSelection()) return;
        renderedDisplays = selection.screens();
        remoteDisplayList.setTag(selection.serverSelection());
        remoteDisplayList.removeAllViews();
        for (RemoteDisplay display : selection.screens()) {
            String unit = getString(R.string.tools_display_selected,
                    displayName(selection, new Target(display.id)), display.width, display.height);
            String label = getString(selection.serverSelection()
                    ? R.string.tools_display_confirmed : R.string.tools_display_crop, unit);
            Button choice = panelAction(remoteDisplayList, R.string.remote_displays, () -> {
                if (!sessions.selectRemoteDisplay(display.id)) showSwitchNotice(getString(R.string.tools_display_failed), true);
            });
            choice.setText(label);
        }
    }

    private void announceDisplaySelection(DisplaySelection previous, DisplaySelection current) {
        Target pending = current.pending();
        if (pending != null && !pending.equals(previous.pending())) {
            showSwitchNotice(getString(R.string.tools_display_changing, displayName(current, pending)), false);
        } else if (current.unconfirmed() && !previous.unconfirmed()) {
            showSwitchNotice(getString(R.string.tools_display_failed), true);
        } else if (pending == null && (previous.pending() != null || !current.selected().equals(previous.selected())
                || !Objects.equals(current.crop(), previous.crop()))) {
            showSwitchNotice(displaySummary(current), true);
        }
    }

    private String displaySummary(DisplaySelection selection) {
        if (selection.unconfirmed()) return getString(R.string.tools_display_failed);
        if (selection.pending() != null)
            return getString(R.string.tools_display_changing, displayName(selection, selection.pending()));
        Crop crop = selection.crop();
        String name = displayName(selection, selection.selected());
        if (crop != null) name = getString(R.string.tools_display_crop,
                selection.selected().displayId() == null ? getString(R.string.tools_crop_custom) : name);
        else if (selection.selectedOnServer() && selection.selected().displayId() != null)
            name = getString(R.string.tools_display_confirmed, name);
        int width = crop == null ? sessions.getFramebufferWidth() : crop.width();
        int height = crop == null ? sessions.getFramebufferHeight() : crop.height();
        return getString(R.string.tools_display_selected, name, width, height);
    }

    private String displayName(DisplaySelection selection, Target target) {
        if (target.displayId() == null) return getString(R.string.tools_display_combined);
        List<RemoteDisplay> screens = selection.screens();
        for (int index = 0; index < screens.size(); index++) {
            if (screens.get(index).id == target.displayId()) return getString(R.string.tools_display_number, index + 1);
        }
        return getString(R.string.tools_display_unknown);
    }

    private void showSwitchNotice(String message, boolean dismiss) {
        ui.removeCallbacks(hideSwitchNotice);
        switchNotice.setText(message);
        switchNotice.setVisibility(View.VISIBLE);
        if (dismiss) ui.postDelayed(hideSwitchNotice, 3_000);
    }

    private void closePresentation() {
        ExternalPresentation old = presentation;
        presentation = null;
        if (old != null) old.dismiss();
    }

    private void updateCaptureButton() {
        captureButton.setText(immersiveMouse ? R.string.disable_capture : R.string.enable_capture);
    }

    private void toggleCapture() {
        immersiveMouse = !immersiveMouse;
        updateCaptureButton();
        cancelInput();
        if (immersiveMouse && (sessions.active() || inputTestPresentation != null)) {
            controlOverlay.close();
            requestImmersiveCapture();
        } else if (touchpad != null && touchpad.hasPointerCapture()) touchpad.releasePointerCapture();
    }

    @Override public boolean acceptsInput() {
        return inputTestPresentation != null ? controlsFocused()
                : sessions != null && sessions.attachedTo(this) && sessions.acceptsInput();
    }

    @Override public void absolute(int x, int y) { sessions.move(x, y); }

    @Override public void relative(InputSource source, float dx, float dy, long timeMs) {
        if (dx == 0 && dy == 0) return;
        dispatchInput(test -> test.move(dx, dy), () -> {
            float density = touchpad.getResources().getDisplayMetrics().density;
            float areaDp = Math.max(touchpad.getWidth(), touchpad.getHeight()) / density;
            sessions.input().relative(source, dx, dy, density, areaDp, timeMs);
        });
    }

    @Override public void resetPointerMotion() { sessions.input().resetMotion(); }

    @Override public void captured(InputSource source, int history, long eventTimeMs) {
        sessions.input().captured(source, history, Math.max(0L, android.os.SystemClock.uptimeMillis() - eventTimeMs));
    }

    @Override public void buttons(int mask) {
        dispatchInput(test -> {
            test.button(mask & ~pressedButtons, true);
            test.button(pressedButtons & ~mask, false);
        }, () -> sessions.input().buttons(mask));
        pressedButtons = mask;
    }

    @Override public void click(int button) {
        dispatchInput(test -> test.click(button), () -> sessions.input().click(button));
    }

    @Override public void wheel(float ticks, long timeMs) {
        dispatchInput(test -> test.scroll(ticks > 0), () -> sessions.input().wheel(ticks, timeMs));
    }

    @Override public void touchScroll(float dy, boolean direct, long timeMs) {
        dispatchInput(test -> test.scroll(dy > 0), () -> sessions.input().touchScroll(
                dy / touchpad.getResources().getDisplayMetrics().density, direct, timeMs));
    }

    private void dispatchInput(java.util.function.Consumer<InputTestPresentation> test, Runnable remote) {
        if (inputTestPresentation != null) test.accept(inputTestPresentation);
        else remote.run();
    }

    private void sendRemote(Runnable remote) {
        if (!diagnosticMode && inputTestPresentation == null) remote.run();
    }

    @Override public void swipe(TrackpadSwipe swipe) { sendRemote(() -> sessions.input().trackpadSwipe(swipe)); }

    @Override public void pinchZoom(boolean zoomIn, TrackpadPinchAction action) {
        sendRemote(() -> sessions.input().pinchZoom(zoomIn, action));
    }

    @Override public void horizontalScroll(float dx, long timeMs) {
        sendRemote(() -> sessions.input().horizontalScroll(
                dx / touchpad.getResources().getDisplayMetrics().density, timeMs));
    }

    @Override public void resetTouchScroll(boolean discardQueued) { sessions.input().resetScroll(true, discardQueued); }

    private boolean handleCapturedPointer(View view, MotionEvent event) {
        if (!controlsFocused() || keyboardVisible || (!sessions.active() && inputTestPresentation == null)) return false;
        if (!acceptsInput()) return true;
        captured(InputSource.CAPTURED_MOUSE, event.getHistorySize(), event.getEventTime());
        int action = event.getActionMasked();
        if (action != MotionEvent.ACTION_CANCEL) {
            int next = TouchpadView.mouseButtons(action, event.getButtonState(), event.getActionButton(), pressedButtons);
            if (next != pressedButtons) buttons(next);
        }
        switch (action) {
            case MotionEvent.ACTION_MOVE:
            case MotionEvent.ACTION_HOVER_MOVE:
                capturedMotion.captured(event, this);
                return true;
            case MotionEvent.ACTION_DOWN:
            case MotionEvent.ACTION_UP:
            case MotionEvent.ACTION_BUTTON_PRESS:
            case MotionEvent.ACTION_BUTTON_RELEASE:
                return true;
            case MotionEvent.ACTION_SCROLL:
                PointerSamples.wheel(event, this);
                return true;
            case MotionEvent.ACTION_CANCEL:
                cancelInput();
                return true;
            default: return false;
        }
    }

    @Override public boolean dispatchKeyEvent(KeyEvent event) {
        if (inputTestPresentation != null && controlsFocused()
                && (event.getAction() == KeyEvent.ACTION_DOWN
                || event.getAction() == KeyEvent.ACTION_UP)) {
            inputTestPresentation.key(event);
            return true;
        }
        if (sessions != null && sessions.attachedTo(this) && KeySyms.forward(event, sessions, InputSource.PHYSICAL_KEYBOARD)) return true;
        return super.dispatchKeyEvent(event);
    }

    @Override public void onDisplayAdded(int displayId) { refreshDisplays(); }
    @Override public void onDisplayChanged(int displayId) { refreshDisplays(); activeOutput().displayChanged(displayId); }

    @Override public void onDisplayRemoved(int displayId) {
        if (outputId() == displayId) returnToPad();
        if (inputTestPresentation != null && inputTestPresentation.getDisplay().getDisplayId() == displayId)
            closeInputTest();
        refreshDisplays();
    }

    @Override protected void onDestroy() {
        if (displayManager != null) displayManager.unregisterDisplayListener(this);
        if (controlOverlay != null) controlOverlay.reset();
        ui.removeCallbacks(hideSwitchNotice);
        cancelInput();
        if (sessions != null && sessions.attachedTo(this)) {
            sessions.detach(this);
            if (!isChangingConfigurations())
                sessions.disconnectWithReason(io.github.externalvnc.common.TransportCloseReason.LIFECYCLE);
        }
        closeInputTest();
        closePresentation();
        image.clear();
        super.onDestroy();
    }
}
