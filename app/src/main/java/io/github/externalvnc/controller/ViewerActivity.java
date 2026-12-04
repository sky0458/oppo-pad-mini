package io.github.externalvnc.controller;

import android.content.Context;
import android.content.Intent;
import android.graphics.Insets;
import android.hardware.display.DisplayManager;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.text.InputType;
import android.view.Display;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.View;
import android.view.WindowInsets;
import android.view.WindowManager;
import android.widget.ArrayAdapter;
import android.widget.Button;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.Spinner;
import android.widget.TextView;

import androidx.activity.OnBackPressedCallback;
import androidx.appcompat.app.AlertDialog;
import androidx.appcompat.app.AppCompatActivity;

import com.google.android.material.button.MaterialButton;
import com.google.android.material.dialog.MaterialAlertDialogBuilder;
import com.google.android.material.floatingactionbutton.FloatingActionButton;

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
import io.github.externalvnc.common.ViewerSettings;
import io.github.externalvnc.service.SessionService;

/** The Activity owns Android windows and input focus. The process owns the VNC session. */
public final class ViewerActivity extends AppCompatActivity implements DisplayManager.DisplayListener,
        SessionService.Observer, TouchGesture.Input {
    static final String EXTRA_SESSION_ID = "sessionId";
    static final int RESULT_CONNECTION_LOST = RESULT_FIRST_USER;
    private static final String EXTRA_DIAGNOSTICS = "externalDiagnostics";
    private static final String INITIAL_REMOTE_DISPLAY = "initialRemoteDisplay";

    // A local crop can be replaced by Apple switching when that layout arrives later.
    private enum InitialRemoteDisplay { WAITING, CROPPED, DONE }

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
    private InitialRemoteDisplay initialRemoteDisplay = InitialRemoteDisplay.WAITING;
    private SessionService sessions;
    private DesktopOutput padOutput;
    private Button touchModeButton, patternButton;
    private boolean directTouch, resumed, restoring, serverPush;
    private long lastFrameDrawMs, lastDrawLogMs, activeEpoch, outputGeneration;
    private boolean outputSwitching;
    private boolean restoreRemoteSelection, selectedAppleDisplay;
    private Long remoteDisplayId;
    private boolean frameDrawPosted;
    private final Runnable drawFrame = this::drawLatestFrame;

    private DisplayManager displayManager;
    private Spinner displaySelector;
    private boolean drawerOpen;
    private boolean keyboardVisible;
    private FrameLayout drawerOverlay;
    private ScrollView drawerPanel;
    private FloatingActionButton floatingMenuButton;
    private FloatingActionButton floatingKeyboardButton;
    private OnScreenKeyboardView onscreenKeyboard;
    private AppLog diagnostics;
    private TextView statusLabel;
    private Button scaleButton, captureButton;
    private Button fpsButton, refreshButton, retryButton, statsButton, exitButton;
    private TextView advancedStats, endpoint;
    private boolean expandedStats;
    private Button remoteDisplaysButton;
    private Button restoreAllDisplaysButton;
    private TextView fpsStatus;
    private TouchpadView touchpad;
    private ExternalPresentation presentation;
    private InputTestPresentation inputTestPresentation;
    private Button inputTestButton;
    private int scaleMode;
    private int pressedButtons;
    private int targetFps = 30;
    private float cursorScale = 1f;
    private float mouseSpeed = 2f;
    private float mouseWheelSpeed;
    private boolean immersiveMouse = true;
    @Override public void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        VncApplication application = (VncApplication) getApplication();
        sessions = application.sessions();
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
        directTouch = options.directTouch;
        targetFps = options.targetFps;
        cursorScale = options.cursorScale;
        mouseSpeed = options.mouseSpeed;
        mouseWheelSpeed = options.mouseWheelSpeed;
        immersiveMouse = options.immersiveMouse;
        restoring = !diagnosticMode && savedInstanceState != null
                && savedInstanceState.getLong("session") == sessionId;
        if (restoring) {
            directTouch = savedInstanceState.getBoolean("directTouch", directTouch);
            immersiveMouse = savedInstanceState.getBoolean("immersiveMouse", immersiveMouse);
            initialRemoteDisplay = InitialRemoteDisplay.valueOf(
                    savedInstanceState.getString(INITIAL_REMOTE_DISPLAY, InitialRemoteDisplay.WAITING.name()));
        }
        if (restoring) {
            selectedAppleDisplay = savedInstanceState.getBoolean("appleDisplaySelected");
            if (savedInstanceState.containsKey("appleDisplayId"))
                remoteDisplayId = savedInstanceState.getLong("appleDisplayId");
            activeEpoch = savedInstanceState.getLong("transportEpoch");
            restoreRemoteSelection = savedInstanceState.getBoolean("restoreRemoteSelection");
        }
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        displayManager = (DisplayManager) getSystemService(DISPLAY_SERVICE);
        displayManager.registerDisplayListener(this, ui);
        buildInterface(diagnosticMode ? 1f : options.buttonOpacity);
        refreshDisplays();
        image.cursorScale = cursorScale;
        touchpad.setScrollSpeeds(options.touchScrollSpeed, mouseWheelSpeed);
        updateCaptureButton();
        if (restoring) {
            setScaleMode(savedInstanceState.getInt("scale"));
            applyRemoteViewport(savedInstanceState.getInt("cropX"), savedInstanceState.getInt("cropY"),
                    savedInstanceState.getInt("cropWidth"), savedInstanceState.getInt("cropHeight"));
            int displayId = savedInstanceState.getInt("output", PAD);
            if (displayId != PAD) selectOutput(displayId);
        }
        updateOutput();
        if (diagnosticMode) {
            image.message = getString(R.string.external_test_help);
            status(image.message);
            openDrawer();
        } else {
            sessions.attach(this);
            if (restoring && savedInstanceState.getBoolean("drawer")) openDrawer();
            else {
                touchpad.requestFocus();
                if (restoring && savedInstanceState.getBoolean("keyboard")) toggleOnscreenKeyboard();
            }
        }
        restoring = false;
        getOnBackPressedDispatcher().addCallback(this, new OnBackPressedCallback(true) {
            @Override public void handleOnBackPressed() {
                if (keyboardVisible) {
                    hideOnscreenKeyboard();
                    requestImmersiveCapture();
                } else if (drawerOpen) closeDrawer();
                else leaveViewer();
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
        out.putInt("cropX", image.cropX);
        out.putInt("cropY", image.cropY);
        out.putInt("cropWidth", image.cropWidth);
        out.putInt("cropHeight", image.cropHeight);
        out.putString(INITIAL_REMOTE_DISPLAY, initialRemoteDisplay.name());
        out.putBoolean("drawer", drawerOpen);
        out.putBoolean("keyboard", keyboardVisible);
        out.putBoolean("directTouch", directTouch);
        out.putLong("transportEpoch", activeEpoch);
        out.putBoolean("restoreRemoteSelection", restoreRemoteSelection);
        out.putBoolean("appleDisplaySelected", selectedAppleDisplay);
        if (remoteDisplayId != null) out.putLong("appleDisplayId", remoteDisplayId);
        out.putBoolean("immersiveMouse", immersiveMouse);
    }

    private void buildInterface(float buttonOpacity) {
        FrameLayout screen = new FrameLayout(this);
        screen.setBackgroundColor(0xff1f2b38);
        setContentView(screen);

        padOutput = new DesktopOutput(this, image, this::showDrawingFailure, this::logDrawnFrame);
        padOutput.setId(R.id.pad_desktop);
        screen.addView(padOutput, new FrameLayout.LayoutParams(-1, -1));
        touchpad = new TouchpadView(this, image, this);
        touchpad.setId(R.id.control_surface);
        touchpad.setOnFocusChangeListener((view, focused) -> {
            if (!focused) cancelInput();
            updateInputFocus();
        });
        screen.addView(touchpad, new FrameLayout.LayoutParams(-1, -1));

        onscreenKeyboard = new OnScreenKeyboardView(this);
        onscreenKeyboard.setKeyListener(sessions::key);
        onscreenKeyboard.setVisibility(View.GONE);
        screen.addView(onscreenKeyboard, new FrameLayout.LayoutParams(-1,
                Math.max(dp(185), getResources().getDisplayMetrics().heightPixels / 2),
                Gravity.BOTTOM));
        screen.addOnLayoutChangeListener((v, left, top, right, bottom, oldLeft, oldTop,
                                          oldRight, oldBottom) -> {
            int half = Math.max(dp(185), (bottom - top) / 2);
            FrameLayout.LayoutParams params = (FrameLayout.LayoutParams)
                    onscreenKeyboard.getLayoutParams();
            if (params.height != half) {
                params.height = half;
                onscreenKeyboard.setLayoutParams(params);
            }
        });

        floatingMenuButton = new FloatingActionButton(this);
        floatingMenuButton.setId(R.id.session_tools);
        floatingMenuButton.setAlpha(buttonOpacity);
        floatingMenuButton.setImageResource(R.drawable.ic_settings);
        floatingMenuButton.setContentDescription(getText(R.string.session_controls));
        floatingMenuButton.setOnClickListener(view -> openDrawer());
        FrameLayout.LayoutParams fabParams = new FrameLayout.LayoutParams(-2, -2, Gravity.TOP | Gravity.END);
        fabParams.topMargin = dp(28);
        fabParams.rightMargin = dp(14);
        screen.addView(floatingMenuButton, fabParams);

        floatingKeyboardButton = new FloatingActionButton(this);
        floatingKeyboardButton.setId(R.id.session_keyboard);
        floatingKeyboardButton.setAlpha(buttonOpacity);
        floatingKeyboardButton.setImageResource(R.drawable.ic_keyboard);
        floatingKeyboardButton.setContentDescription(getText(R.string.session_keyboard));
        floatingKeyboardButton.setOnClickListener(view -> toggleOnscreenKeyboard());
        FrameLayout.LayoutParams keyboardFab = new FrameLayout.LayoutParams(-2, -2, Gravity.TOP | Gravity.END);
        keyboardFab.topMargin = dp(95);
        keyboardFab.rightMargin = dp(14);
        screen.addView(floatingKeyboardButton, keyboardFab);
        if (diagnosticMode) floatingKeyboardButton.setVisibility(View.GONE);

        drawerOverlay = new FrameLayout(this);
        drawerOverlay.setId(R.id.connection_menu);
        drawerOverlay.setBackgroundColor(0xb9000000);
        drawerOverlay.setClickable(true);
        drawerOverlay.setVisibility(View.GONE);
        drawerOverlay.setOnClickListener(v -> closeDrawer());
        screen.addView(drawerOverlay, new FrameLayout.LayoutParams(-1, -1));

        ScrollView drawerScroll = new ScrollView(this);
        drawerPanel = drawerScroll;
        drawerScroll.setBackgroundColor(Ui.color(this, com.google.android.material.R.attr.colorSurface));
        drawerScroll.setFillViewport(false);
        drawerScroll.setClickable(true);
        int drawerWidth = Math.min(dp(460),
                Math.round(getResources().getDisplayMetrics().widthPixels * .92f));
        FrameLayout.LayoutParams drawerParams = new FrameLayout.LayoutParams(drawerWidth,
                -1, Gravity.END);
        drawerOverlay.addView(drawerScroll, drawerParams);

        LinearLayout layout = new LinearLayout(this);
        layout.setOrientation(LinearLayout.VERTICAL);
        layout.setPadding(dp(12), dp(16), dp(12), dp(26));

        drawerScroll.addView(layout, new ScrollView.LayoutParams(-1, -2));

        if (android.os.Build.VERSION.SDK_INT >= 30) {
            screen.setOnApplyWindowInsetsListener((view, insets) -> {
                Insets safe = insets.getInsets(WindowInsets.Type.displayCutout()
                        | WindowInsets.Type.systemBars());
                FrameLayout.LayoutParams position = (FrameLayout.LayoutParams)
                        floatingMenuButton.getLayoutParams();
                position.topMargin = Math.max(dp(14), safe.top + dp(10));
                position.rightMargin = Math.max(dp(14), safe.right + dp(10));
                floatingMenuButton.setLayoutParams(position);
                FrameLayout.LayoutParams keyboardPosition = (FrameLayout.LayoutParams)
                        floatingKeyboardButton.getLayoutParams();
                keyboardPosition.topMargin = position.topMargin + dp(66);
                keyboardPosition.rightMargin = position.rightMargin;
                floatingKeyboardButton.setLayoutParams(keyboardPosition);
                layout.setPadding(dp(12) + safe.left, Math.max(dp(16), safe.top + dp(8)),
                        dp(12) + safe.right, Math.max(dp(26), safe.bottom + dp(12)));
                return insets;
            });
        }

        LinearLayout titleRow = row(layout);
        TextView heading = Ui.text(this, getText(diagnosticMode ? R.string.settings_external_test : R.string.session_controls),
                com.google.android.material.R.style.TextAppearance_Material3_TitleLarge);
        titleRow.addView(heading, new LinearLayout.LayoutParams(0, -2, 2));
        Button close = button(titleRow, getString(R.string.session_close_controls), 1);
        close.setOnClickListener(view -> closeDrawer());
        statusLabel = label("", 14);
        statusLabel.setTextColor(Ui.color(this, com.google.android.material.R.attr.colorOnSurfaceVariant));
        layout.addView(statusLabel);
        if (!diagnosticMode) {
            endpoint = label("", 14);
            endpoint.setTextColor(statusLabel.getCurrentTextColor());
            layout.addView(endpoint);

            section(layout, R.string.quality_title);
            fpsButton = button(row(layout), getString(R.string.quality_title), 1);
            fpsButton.setOnClickListener(view -> showQualitySettings());
            fpsStatus = label("", 14);
            layout.addView(fpsStatus);
            LinearLayout actions = row(layout);
            refreshButton = button(actions, getString(R.string.session_redraw), 1);
            refreshButton.setOnClickListener(view -> {
                prepareImageRecovery();
                if (!sessions.refreshAndRebuild()) status(getString(R.string.session_disconnected));
            });
            retryButton = button(actions, getString(R.string.session_retry_now), 1);
            retryButton.setOnClickListener(view -> sessions.retryNow());
            statsButton = button(row(layout), getString(R.string.quality_show_diagnostics), 1);
            advancedStats = label("", 13);
            advancedStats.setVisibility(View.GONE);
            statsButton.setOnClickListener(view -> {
                expandedStats = !expandedStats;
                advancedStats.setVisibility(expandedStats ? View.VISIBLE : View.GONE);
                statsButton.setText(expandedStats ? R.string.quality_hide_diagnostics
                        : R.string.quality_show_diagnostics);
                if (expandedStats) onTransportStatus(sessions.transportStatus());
            });
            layout.addView(advancedStats);
        }

        section(layout, R.string.local_display);
        LinearLayout monitors = row(layout);
        displaySelector = new Spinner(this);
        displaySelector.setId(R.id.local_display);
        monitors.addView(displaySelector, new LinearLayout.LayoutParams(0, dp(48), 2));
        Button applyOutput = button(monitors, getString(R.string.apply_output), 1);
        applyOutput.setOnClickListener(view -> {
            selectOutput(selectedOutputId());
            refreshDisplays();
        });

        if (diagnosticMode) {
            LinearLayout diagnosticsRow = row(layout);
            patternButton = button(diagnosticsRow, getString(R.string.hdmi_pattern), 1);
            patternButton.setOnClickListener(view -> togglePattern());
            inputTestButton = button(diagnosticsRow, getString(R.string.input_test), 1);
            inputTestButton.setOnClickListener(view -> {
                if (inputTestPresentation != null) closeInputTest();
                else openInputTest();
            });
        } else {
            section(layout, R.string.session_displays_section);
            LinearLayout remote = row(layout);
            remoteDisplaysButton = button(remote, getString(R.string.remote_displays), 1);
            remoteDisplaysButton.setOnClickListener(view -> showRemoteDisplays());
            Button resolution = button(remote, getString(R.string.session_resolution), 1);
            resolution.setOnClickListener(view -> showResolutionOptions());
            restoreAllDisplaysButton = button(row(layout), getString(R.string.display_restore_all), 1);
            restoreAllDisplaysButton.setVisibility(View.GONE);
            restoreAllDisplaysButton.setOnClickListener(view -> {
                cancelInput();
                if (sessions.restoreAllDisplays()) {
                    selectedAppleDisplay = true;
                    remoteDisplayId = null;
                    setRemoteViewport(0, 0, 0, 0);
                }
            });
            LinearLayout imageRow = row(layout);
            scaleButton = button(imageRow, getResources().getStringArray(R.array.scale_modes)[0], 1);
            scaleButton.setOnClickListener(view -> setScaleMode((scaleMode + 1) % 3));
            section(layout, R.string.session_input_section);
        }

        LinearLayout input = row(layout);
        if (!diagnosticMode) {
            touchModeButton = button(input, "", 1);
            touchModeButton.setOnClickListener(view -> {
                directTouch = !directTouch;
                updateOutput();
            });
        }
        captureButton = button(input, "", 1);
        captureButton.setOnClickListener(view -> toggleCapture());
        exitButton = button(row(layout), getString(diagnosticMode ? R.string.diagnostic_exit : R.string.disconnect), 1);
        exitButton.setOnClickListener(view -> {
            if (sessions.state() == SessionService.State.RECONNECT_WAIT
                    || sessions.state() == SessionService.State.RECONNECTING) sessions.disconnect();
            else leaveViewer();
        });

        touchpad.setCaptureListener(hasCapture -> {

            diagnostics.log(LogLevel.DEBUG, "INPUT", "Pointer capture=" + hasCapture);
            updateCaptureButton();
            if (!hasCapture) {
                pressedButtons = 0;
                sessions.releaseInput();
            }
            if (inputTestPresentation != null) {
                inputTestPresentation.captured(hasCapture);
                status(hasCapture ? "鼠标已捕获：移动鼠标，观察 HDMI 绿色虚拟光标。"
                        : "鼠标未捕获：在 Pad 触控板区域仍可以测试移动。");
            }
        });
        touchpad.setOnCapturedPointerListener(this::handleCapturedPointer);
    }

    private void section(LinearLayout layout, int title) {
        TextView heading = Ui.text(this, getText(title), com.google.android.material.R.style.TextAppearance_Material3_TitleMedium);
        heading.setPadding(0, dp(12), 0, dp(4));
        layout.addView(heading);
    }

    private void showQualitySettings() {
        ScrollView scroll = new ScrollView(this);
        ViewerSettings currentSettings = sessions.viewerSettings();
        AlertDialog[] holder = new AlertDialog[1];
        Runnable reconnectNow = sessions.canRetry() ? () -> {
            if (holder[0] != null) holder[0].dismiss();
            sessions.retryNow();
        } : null;
        QualityControls controls = new QualityControls(this, currentSettings.quality, currentSettings.encodingMode,
                currentSettings.trafficControl,
                sessions::changeQuality, sessions::changeEncodingMode, sessions::changeTrafficPreferences, reconnectNow);
        int padding = dp(20);
        controls.setPadding(padding, dp(6), padding, dp(12));
        scroll.addView(controls);
        holder[0] = new MaterialAlertDialogBuilder(this).setTitle(R.string.quality_title).setView(scroll)
                .setPositiveButton(android.R.string.ok, null).show();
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

    private void showResolutionOptions() {
        if (sessions.state() != SessionService.State.CONNECTED || !sessions.supportsRemoteResize()) {
            showResolutionHelp();
            return;
        }
        String[] options = {"1280 × 720", "1600 × 900", "1920 × 1080",
                "2560 × 1440", "2880 × 1800", "3840 × 2160", "自定义…"};
        new MaterialAlertDialogBuilder(this)
                .setTitle("远端桌面分辨率")
                .setItems(options, (dialog, index) -> {
                    if (index == options.length - 1) { showCustomResolution(); return; }
                    int[][] modes = {{1280, 720}, {1600, 900}, {1920, 1080},
                            {2560, 1440}, {2880, 1800}, {3840, 2160}};
                    requestRemoteResolution(modes[index][0], modes[index][1]);
                })
                .setNeutralButton("能力说明", (dialog, which) -> showResolutionHelp())
                .setNegativeButton("取消", null).show();
    }

    private void showRemoteDisplays() {
        if (!sessions.active()) { status("请先连接 VNC，再选择 Mac 的显示器。"); return; }
        List<RemoteDisplay> remote = sessions.getRemoteDisplays();
        boolean appleSwitch = sessions.supportsDisplaySwitch();
        List<String> choices = new ArrayList<>();
        choices.add("完整远端桌面 / 所有显示器");
        for (int n = 0; n < remote.size(); n++) {
            RemoteDisplay display = remote.get(n);
            choices.add("显示器 " + (n + 1) + (display.primary ? "（主屏）" : "")
                    + " · " + display.width + "×" + display.height
                    + (appleSwitch ? " · 服务端切换" : " · 本地裁切"));
        }
        choices.add("手动区域（X、Y、宽、高）…");
        choices.add("左右双屏：左半幅");
        choices.add("左右双屏：右半幅");
        new MaterialAlertDialogBuilder(this)
                .setTitle("Mac 远端显示器")
                .setItems(choices.toArray(new String[0]), (dialog, selected) -> {
                    if (selected == 0) {
                        initialRemoteDisplay = InitialRemoteDisplay.DONE;
                        if (!sessions.supportsDisplaySwitch() || !requestRemoteDisplay(null)) {
                            applyRemoteViewport(0, 0, 0, 0);
                            sessions.requestFullRefresh();
                        }
                        status("显示完整远端桌面。" );
                    } else if (selected <= remote.size()) {
                        RemoteDisplay d = remote.get(selected - 1);
                        initialRemoteDisplay = InitialRemoteDisplay.DONE;
                        if (appleSwitch) {
                            if (!requestRemoteDisplay(d.id))
                                status("Mac 不接受显示器切换请求，请查看日志。");
                            else
                                status("已请求切换到 Mac 显示器 " + selected + "，等待服务器更新。" );
                        } else {
                            applyRemoteViewport(d.x, d.y, d.width, d.height);
                            status("已裁切远端显示器 " + selected
                                    + "；服务端未提供主动切换接口。" );
                        }
                    } else if (selected == remote.size() + 1) showCustomRemoteViewport();
                    else {
                        int w = sessions.getFramebufferWidth(), h = sessions.getFramebufferHeight();
                        if (w <= 1 || h <= 0) { status("远端尺寸尚不可用。" ); return; }
                        int half = w / 2;
                        boolean right = selected == remote.size() + 3;
                        initialRemoteDisplay = InitialRemoteDisplay.DONE;
                        applyRemoteViewport(right ? half : 0, 0,
                                right ? w - half : half, h);
                        status("已按左右两半裁切；仅适用于远端正在输出组合画面的情况。" );
                    }
                })
                .setNeutralButton("能力说明", (dialog, which) -> new MaterialAlertDialogBuilder(this)
                        .setTitle("为什么可能看不到第二屏？")
                        .setMessage("优先使用 Apple DisplayInfo / SetDisplay 扩展让 Mac 切换真实显示器；"
                                + "其他 VNC 服务端如果报告了 ExtendedDesktopSize 多屏布局，"
                                + "则在接收到的组合桌面里裁切显示。\n\n"
                                + "若 Mac 只传送单个显示器的画面、也不返回任何显示器列表，"
                                + "普通 VNC 客户端无法凭空获取另一块屏幕。"
                                + "手动区域与左右半幅仅用于服务器已经发送组合桌面的情况。")
                        .setPositiveButton("知道了", null).show())
                .setNegativeButton("取消", null).show();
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
                        if (x < 0 || y < 0 || w < 64 || h < 64
                                || (long) x + w > sessions.getFramebufferWidth()
                                || (long) y + h > sessions.getFramebufferHeight())
                            throw new NumberFormatException();
                        initialRemoteDisplay = InitialRemoteDisplay.DONE;
                        applyRemoteViewport(x, y, w, h);
                        status("已显示远端区域 (" + x + "," + y + ") " + w + "×" + h);
                    } catch (NumberFormatException error) {
                        status("区域无效：请输入远端帧缓冲内的 X、Y、宽度、高度。");
                    }
                }).setNegativeButton("取消", null).show();
    }

    private void applyRemoteViewport(int x, int y, int w, int h) {
        cancelInput();
        setRemoteViewport(x, y, w, h);
    }

    private void setRemoteViewport(int x, int y, int w, int h) {
        image.cropX = x;
        image.cropY = y;
        image.cropWidth = w;
        image.cropHeight = h;
        sessions.setPointerViewport(x, y, w, h);
        activeOutput().redraw();
    }

    private boolean requestRemoteDisplay(Long id) {
        cancelInput();
        if (!sessions.selectAppleDisplay(id)) return false;
        selectedAppleDisplay = true;
        remoteDisplayId = id;
        setRemoteViewport(0, 0, 0, 0);
        return true;
    }

    private void selectDefaultRemoteDisplay() {
        if (initialRemoteDisplay == InitialRemoteDisplay.DONE) return;
        boolean canSwitch = sessions.supportsDisplaySwitch();
        List<RemoteDisplay> remote = sessions.getRemoteDisplays();
        if (remote.size() < 2) return;
        RemoteDisplay first = remote.get(0);
        if (canSwitch) {
            initialRemoteDisplay = InitialRemoteDisplay.DONE;
            requestRemoteDisplay(first.id);
        } else if (initialRemoteDisplay == InitialRemoteDisplay.WAITING && image.bitmap != null
                && first.x >= 0 && first.y >= 0
                && (long) first.x + first.width <= image.bitmap.getWidth()
                && (long) first.y + first.height <= image.bitmap.getHeight()) {
            initialRemoteDisplay = InitialRemoteDisplay.CROPPED;
            applyRemoteViewport(first.x, first.y, first.width, first.height);
        }
    }

    private boolean controlsFocused() {
        return resumed && !drawerOpen && hasWindowFocus() && touchpad != null && touchpad.isFocused();
    }

    private void updateInputFocus() {
        if (sessions != null && sessions.attachedTo(this)) {
            boolean visible = resumed && !activeOutput().frame.showsPattern();
            FramePipelineProgress.OutputType type = presentation == null
                    ? FramePipelineProgress.OutputType.PAD : FramePipelineProgress.OutputType.HDMI;
            sessions.setOutputState(type, outputGeneration, visible, outputSwitching);
            sessions.focus(controlsFocused() && image.bitmap != null && !activeOutput().frame.showsPattern()
                    && !activeOutput().frame.drawFailed());
        }
    }

    private void requestImmersiveCapture() {
        if (touchpad == null || !immersiveMouse || keyboardVisible || !controlsFocused()) return;
        touchpad.post(() -> {
            if (immersiveMouse && !keyboardVisible && controlsFocused()
                    && (sessions.state() == SessionService.State.CONNECTED || inputTestPresentation != null)
                    && !touchpad.hasPointerCapture()) touchpad.requestPointerCapture();
        });
    }

    private void cancelInput() {
        if (touchpad != null) touchpad.cancelInput();
        if (onscreenKeyboard != null) onscreenKeyboard.releaseModifiers();
        if (sessions != null && sessions.attachedTo(this)) sessions.releaseInput();
        if (inputTestPresentation != null) inputTestPresentation.button(pressedButtons, false);
        pressedButtons = 0;
    }

    @Override protected void onResume() {
        super.onResume();
        resumed = true;
        updateInputFocus();
        requestImmersiveCapture();
    }

    @Override protected void onPause() {
        resumed = false;
        if (sessions != null && sessions.attachedTo(this)) {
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
        if (hasFocus) {
            applyPadImmersive();
            updateInputFocus();
            requestImmersiveCapture();
        } else {
            cancelInput();
            if (sessions != null && sessions.attachedTo(this)) sessions.focus(false);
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

    private void showCustomResolution() {
        LinearLayout inputs = new LinearLayout(this);
        inputs.setPadding(dp(12), dp(4), dp(12), dp(4));
        EditText widthField = new EditText(this);
        EditText heightField = new EditText(this);
        widthField.setHint("宽度，例如 1920");
        heightField.setHint("高度，例如 1080");
        widthField.setInputType(InputType.TYPE_CLASS_NUMBER);
        heightField.setInputType(InputType.TYPE_CLASS_NUMBER);
        inputs.setOrientation(LinearLayout.VERTICAL);
        inputs.addView(widthField);
        inputs.addView(heightField);
        new MaterialAlertDialogBuilder(this).setTitle("自定义远端分辨率")
                .setView(inputs).setPositiveButton("申请调整", (dialog, which) -> {
                    try {
                        int w = Integer.parseInt(widthField.getText().toString());
                        int h = Integer.parseInt(heightField.getText().toString());
                        if (w < 320 || h < 240 || (long) w * h > 16_777_216L)
                            throw new NumberFormatException();
                        requestRemoteResolution(w, h);
                    } catch (NumberFormatException ex) {
                        status("无效分辨率：宽度至少 320、高度至少 240、总像素最多 1677 万。");
                    }
                }).setNegativeButton("取消", null).show();
    }

    private void requestRemoteResolution(int width, int height) {
        if (!sessions.active() || !sessions.supportsRemoteResize()) {
            showResolutionHelp();
            return;
        }
        if (sessions.requestDesktopResize(width, height))
            status("已向远端请求 " + width + "×" + height + "；等待服务端确认。 ");
        else status("请求失败：连接未就绪或分辨率超出范围。");
    }

    private void showResolutionHelp() {
        new MaterialAlertDialogBuilder(this)
                .setTitle("macOS VNC 分辨率限制")
                .setMessage("标准 VNC 只能在服务器声明 ExtendedDesktopSize 能力时，"
                        + "修改真实远端桌面分辨率。\n\n"
                        + "当前连接" + (sessions.active() && sessions.supportsRemoteResize()
                            ? "已声明支持，可选择预设或自定义尺寸。"
                            : "未声明支持；macOS 内置屏幕共享通常不支持该功能。"
                            + "\n请在 Mac『系统设置 → 显示器』调整分辨率后，返回本应用点击『远端重绘』；"
                            + "也可调节『画面：适应/裁切/拉伸』，但后者不会改变远端像素数。"))
                .setPositiveButton("知道了", null).show();
    }

    private TextView label(String text, int sp) {
        TextView label = new TextView(this);
        label.setText(text);
        label.setTextSize(sp);
        label.setPadding(dp(4), dp(3), dp(4), dp(3));
        return label;
    }

    private void openDrawer() {
        if (drawerOpen) return;
        drawerOpen = true;
        hideOnscreenKeyboard();
        if (touchpad != null && touchpad.hasPointerCapture()) touchpad.releasePointerCapture();
        cancelInput();
        updateInputFocus();
        if (drawerOverlay != null) drawerOverlay.setVisibility(View.VISIBLE);
        if (drawerPanel != null) {
            drawerPanel.animate().cancel();
            drawerPanel.setTranslationX(drawerPanel.getLayoutParams().width);
            drawerPanel.animate().translationX(0f).setDuration(200).start();
        }
    }

    private void closeDrawer() {
        if (!drawerOpen) return;
        drawerOpen = false;
        if (drawerPanel != null) {
            drawerPanel.animate().cancel();
            drawerPanel.animate().translationX(drawerPanel.getLayoutParams().width)
                    .setDuration(180).withEndAction(() -> {
                        if (!drawerOpen && drawerOverlay != null)
                            drawerOverlay.setVisibility(View.GONE);
                    }).start();
        } else if (drawerOverlay != null) drawerOverlay.setVisibility(View.GONE);
        if (touchpad != null) touchpad.requestFocus();
        updateInputFocus();
        requestImmersiveCapture();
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
        if (drawerOpen) closeDrawer();
        if (touchpad != null && touchpad.hasPointerCapture()) touchpad.releasePointerCapture();
        onscreenKeyboard.setVisibility(View.VISIBLE);
        if (touchpad != null) touchpad.requestFocus();
        updateInputFocus();
        floatingKeyboardButton.setSelected(true);
        diagnostics.log(LogLevel.DEBUG, "INPUT", "87-key onscreen keyboard opened");
    }

    private void hideOnscreenKeyboard() {
        if (!keyboardVisible) return;
        keyboardVisible = false;
        onscreenKeyboard.releaseModifiers();
        onscreenKeyboard.setVisibility(View.GONE);
        floatingKeyboardButton.setSelected(false);
        diagnostics.log(LogLevel.DEBUG, "INPUT", "87-key onscreen keyboard closed");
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

    private void reportFailure(String category, BusinessException failure) {
        LogLevel level = switch (failure.code()) {
            case INTERNAL_ERROR, RENDER_FAILED -> LogLevel.ERROR;
            default -> LogLevel.WARN;
        };
        diagnostics.log(level, category, AppLog.safeFailure(failure));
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
            next = new ExternalPresentation(this, display, image, this::showDrawingFailure, this::logDrawnFrame);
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
        diagnostics.log(LogLevel.INFO, "DISPLAY", "Selected external display #" + id);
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
        openDrawer();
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
        touchpad.setMode(pad, directTouch);
        if (touchModeButton != null) {
            touchModeButton.setText(pad && directTouch ? R.string.direct_touch : R.string.relative_touch);
            touchModeButton.setEnabled(pad);
        }
        if (patternButton != null)
            patternButton.setText(activeOutput().frame.showsPattern() ? R.string.close_pattern : R.string.hdmi_pattern);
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
            closeDrawer();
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
            long nextEpoch = sessions.transportStatus().epoch();
            if (activeEpoch != 0 && nextEpoch != activeEpoch) restoreRemoteSelection = selectedAppleDisplay;
            activeEpoch = nextEpoch;
            image.message = getString(restoring ? R.string.session_recovering : R.string.session_waiting);
            activeOutput().redraw();
            onDisplaysChanged();
            status(getString(R.string.connected_desktop, sessions.desktop(),
                    sessions.getFramebufferWidth(), sessions.getFramebufferHeight()));
            updateInputFocus();
            return;
        }
        cancelInput();
        if (hasCurrentSession()) {
            updateInputFocus();
            return;
        }
        hideOnscreenKeyboard();
        image.bitmap = null;
        if (state == SessionService.State.FAILED && sessions.id() == sessionId)
            setResult(RESULT_CONNECTION_LOST, new Intent().putExtra(EXTRA_SESSION_ID, sessionId));
        finish();
    }

    @Override public void onFrame(SessionService.Frame frame) {
        if (!sessions.acceptsFrame(frame)) return;
        boolean resized = image.bitmap == null || image.bitmap.getWidth() != frame.width
                || image.bitmap.getHeight() != frame.height || image.frameEpoch != frame.epoch
                || image.frameGeneration != frame.generation;
        if (resized) cancelInput();
        long started = System.nanoTime();
        try {
            image.apply(frame);
        } catch (RuntimeException error) {
            showDrawingFailure(new BusinessException(Code.RENDER_FAILED, error));
            return;
        }
        image.frameStalled = false;
        sessions.frameApplied(frame, System.nanoTime() - started);
        if (resized && (image.cropWidth > 0 || image.cropHeight > 0)) {
            var valid = image.viewport(frame.width, frame.height);
            setRemoteViewport(valid.x, valid.y, valid.width, valid.height);
        }
        if (initialRemoteDisplay == InitialRemoteDisplay.WAITING) selectDefaultRemoteDisplay();
        scheduleFrameDraw();
        if (resized) updateInputFocus();
    }

    @Override public void onRenderRecovery() {
        prepareImageRecovery();
        status(getString(R.string.session_local_recovery));
    }

    @Override public void onLocalRedrawRequested(boolean rebindOutput) {
        if (diagnosticMode || isDestroyed() || !sessions.attachedTo(this)) return;
        activeOutput().frame.retryDrawing();
        if (rebindOutput && presentation != null) {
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

    private void scheduleFrameDraw() {
        if (frameDrawPosted) return;
        long deadline = lastFrameDrawMs + (1000L + targetFps - 1) / targetFps;
        if (!serverPush || SystemClock.uptimeMillis() >= deadline) drawLatestFrame();
        else frameDrawPosted = ui.postAtTime(drawFrame, deadline);
    }

    private void drawLatestFrame() {
        frameDrawPosted = false;
        if (!hasCurrentSession() || !sessions.attachedTo(this)) return;
        lastFrameDrawMs = SystemClock.uptimeMillis();
        activeOutput().redraw();
    }

    private void logDrawnFrame(RemoteFrameView view, long sequence) {
        if (!resumed || activeOutput().frame != view || !sessions.attachedTo(this)) return;
        sessions.frameDrawn(image.frameEpoch, image.frameGeneration, sequence);
        if (!diagnostics.level().includes(LogLevel.DEBUG)) return;
        long now = SystemClock.uptimeMillis();
        if (lastDrawLogMs != 0 && now - lastDrawLogMs < 2000) return;
        lastDrawLogMs = now;
        diagnostics.log(LogLevel.DEBUG, "RENDER", "Frame drawn=" + sequence);
    }

    @Override public void onFrameRefreshState(FrameRefreshState state) {
        if (state == FrameRefreshState.REFRESHING) return;
        boolean stalled = state == FrameRefreshState.STALLED;
        if (image.frameStalled == stalled) return;
        image.frameStalled = stalled;
        updateOverlay(sessions.transportStatus());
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
        if (message != null && image.bitmap != null && (sessions.state() != SessionService.State.CONNECTED
                || info.sync() != FrameSyncState.SYNCED)) {
            message = getString(R.string.session_stale_overlay, message);
        }
        if (!Objects.equals(image.overlay, message)) {
            image.overlay = message;
            activeOutput().redraw();
        }
    }

    @Override public void onTransportStatus(SessionService.TransportStatus info) {
        if (diagnosticMode || fpsButton == null || !sessions.attachedTo(this)) return;
        serverPush = info.serverPush();
        if (targetFps != info.targetFps() && info.targetFps() > 0) {
            targetFps = info.targetFps();
            if (frameDrawPosted) {
                ui.removeCallbacks(drawFrame);
                frameDrawPosted = false;
                scheduleFrameDraw();
            }
        }
        refreshButton.setEnabled(sessions.state() == SessionService.State.CONNECTED);
        boolean retrying = sessions.state() == SessionService.State.RECONNECT_WAIT
                || sessions.state() == SessionService.State.RECONNECTING;
        exitButton.setText(retrying ? R.string.session_cancel_retry : R.string.disconnect);
        retryButton.setEnabled(sessions.canRetry());
        updateOverlay(info);
        if (sessions.state() == SessionService.State.RECONNECT_WAIT || sessions.state() == SessionService.State.RECONNECTING
                || sessions.state() == SessionService.State.FAILED) {
            String message = image.overlay;
            if (sessions.failure() != null && sessions.state() != SessionService.State.FAILED) {
                if (message == null) message = "";
                message = getString(R.string.session_retry_reason, message, getString(Ui.failureLabel(sessions.failure())));
            }
            status(message);
        }
        if (endpoint != null) endpoint.setText(sessions.endpointFamily() == null ? ""
                : getString(R.string.session_endpoint, getString(Ui.connectionLabel(sessions.connectionMode())),
                        getString(Ui.endpointLabel(sessions.endpointFamily()))));
        ViewerSettings currentSettings = sessions.viewerSettings();
        QualitySettings configured = currentSettings.quality;
        EncodingMode configuredEncoding = currentSettings.encodingMode;
        EncodingCapabilities caps = info.encoding();
        EncodingStatistics encStats = info.encodingStats();
        FrameRecoveryStatus recovery = info.recovery();
        FramePipelineProgress.Snapshot pipeline = info.pipeline();
        fpsButton.setText(QualityControls.modeLabel(configured.mode()));
        String policy = getString(configured.fixedFps() == 0 ? R.string.quality_cap_value
                : R.string.quality_fixed_value, configured.fixedFps() == 0 ? configured.cap() : configured.fixedFps());
        StringBuilder text = new StringBuilder(getString(serverPush ? R.string.quality_push_target
                : R.string.quality_request_target, targetFps, policy));

        if (recovery != null) {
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
        if (restoreAllDisplaysButton != null) {
            boolean showRestoreAll = tc != null && tc.displayScope().canRestoreAllDisplays();
            restoreAllDisplaysButton.setVisibility(showRestoreAll ? View.VISIBLE : View.GONE);
        }
        text.append('\n').append(getString(R.string.quality_metrics_fps, number(sample == null ? -1 : sample.receiveFps()),
                number(sample == null ? -1 : sample.applyFps()), number(sample == null ? -1 : sample.drawFps())));
        text.append('\n').append(getString(R.string.quality_metrics_mbps, number(sample == null ? -1 : sample.rxMbps()),
                number(sample == null ? -1 : sample.txMbps())));
        text.append('\n').append(getString(R.string.traffic_sidebar_estimate, formatTrafficPerMin(traffic)));

        if (serverPush && tc != null) {
            var push = tc.applePush();
            var phase = push.phase();
            if (phase == io.github.externalvnc.common.TrafficControlMode.VerificationPhase.REQUESTED
                    || phase == io.github.externalvnc.common.TrafficControlMode.VerificationPhase.WAITING_SEND) {
                text.append('\n').append(getText(R.string.traffic_sidebar_apple_push_waiting_send));
            } else if (phase == io.github.externalvnc.common.TrafficControlMode.VerificationPhase.ROLLING_BACK) {
                text.append('\n').append(getText(R.string.traffic_sidebar_apple_push_rolling_back));
            } else if (push.verifying()
                    || phase == io.github.externalvnc.common.TrafficControlMode.VerificationPhase.WAITING_VERIFY) {
                text.append('\n').append(getText(R.string.traffic_sidebar_apple_push_verifying));
            } else if (phase == io.github.externalvnc.common.TrafficControlMode.VerificationPhase.INCONCLUSIVE) {
                text.append('\n').append(getText(R.string.traffic_sidebar_apple_push_inconclusive));
            } else if (phase == io.github.externalvnc.common.TrafficControlMode.VerificationPhase.UNSUPPORTED
                    || phase == io.github.externalvnc.common.TrafficControlMode.VerificationPhase.FAILED
                    || push.rolledBack()) {
                text.append('\n').append(getText(R.string.traffic_sidebar_apple_push_unsupported));
            } else if (push.isEffectiveAppleControl()
                    && push.mode() == io.github.externalvnc.common.TrafficControlMode.PushMode.THROTTLED_PUSH) {
                text.append('\n').append(getString(R.string.traffic_sidebar_apple_push_throttled, push.intervalMs()));
            } else if (push.isEffectiveAppleControl()
                    && push.mode() == io.github.externalvnc.common.TrafficControlMode.PushMode.REQUEST_PACED) {
                text.append('\n').append(getText(R.string.traffic_sidebar_apple_push_request_paced));
            } else {
                text.append('\n').append(getText(R.string.traffic_sidebar_apple_push_default));
            }
        }
        if (tc != null) {
            if (tc.state() == io.github.externalvnc.common.TrafficControlStatus.State.PAUSED_BY_RECOVERY) {
                text.append('\n').append(getText(R.string.traffic_sidebar_paused_recovery));
            } else if (tc.pressure().isStressed()) {
                text.append('\n').append(getString(R.string.traffic_sidebar_pressure,
                        getString(pressureTypeLabel(tc.pressure().type())),
                        getString(pressureLevelLabel(tc.pressure().level()))));
            }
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

        if (image.bitmap != null || sessions.getFramebufferWidth() > 0) {
            int width = sessions.getFramebufferWidth(), height = sessions.getFramebufferHeight();
            if (image.bitmap != null && (width == 0 || height == 0)) {
                width = image.bitmap.getWidth();
                height = image.bitmap.getHeight();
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
        int count = sessions.getRemoteDisplays().size();
        remoteDisplaysButton.setText(count == 0 ? getString(R.string.remote_displays)
                : getString(R.string.remote_display_count, count));
        if (restoreRemoteSelection && count > 0 && sessions.supportsDisplaySwitch()) {
            restoreRemoteSelection = false;
            if (requestRemoteDisplay(remoteDisplayId)) return;
            selectedAppleDisplay = false;
            remoteDisplayId = null;
            initialRemoteDisplay = InitialRemoteDisplay.WAITING;
            status(getString(R.string.session_display_fallback));
        }
        selectDefaultRemoteDisplay();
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
            closeDrawer();
            requestImmersiveCapture();
        } else if (touchpad != null && touchpad.hasPointerCapture()) touchpad.releasePointerCapture();
    }

    @Override public void absolute(int x, int y) { sessions.move(x, y); }

    @Override public void relative(float dx, float dy) {
        if (inputTestPresentation != null) inputTestPresentation.move(dx, dy);
        else sessions.sendRelativeMove(dx * sessions.getInteractionWidth() / Math.max(1, touchpad.getWidth()) * mouseSpeed,
                dy * sessions.getInteractionHeight() / Math.max(1, touchpad.getHeight()) * mouseSpeed);
    }

    @Override public void buttons(int mask) {
        if (inputTestPresentation != null) {
            inputTestPresentation.button(mask & ~pressedButtons, true);
            inputTestPresentation.button(pressedButtons & ~mask, false);
        } else sessions.setButtons(mask);
        pressedButtons = mask;
    }

    @Override public void click(int button) {
        if (inputTestPresentation != null) inputTestPresentation.click(button);
        else sessions.click(button);
    }

    @Override public void scroll(boolean up, int steps) {
        if (inputTestPresentation != null) {
            for (int i = 0; i < steps; i++) inputTestPresentation.scroll(up);
        } else sessions.scrollSteps(up, steps);
    }

    private boolean handleCapturedPointer(View view, MotionEvent event) {
        if (!controlsFocused() || keyboardVisible || (!sessions.active() && inputTestPresentation == null)) return false;
        switch (event.getActionMasked()) {
            case MotionEvent.ACTION_MOVE:
            case MotionEvent.ACTION_HOVER_MOVE:
                // Captured pointer motion is relative, not an absolute position in the view.
                float dx = event.getAxisValue(MotionEvent.AXIS_RELATIVE_X);
                float dy = event.getAxisValue(MotionEvent.AXIS_RELATIVE_Y);
                if (dx == 0f && dy == 0f) {
                    dx = event.getX();
                    dy = event.getY();
                }
                if (inputTestPresentation != null) inputTestPresentation.move(dx, dy);
                else {
                    float ratio = sessions.getInteractionWidth() / (float) Math.max(1, touchpad.getWidth());
                    float gain = Math.max(1f, ratio) * mouseSpeed;
                    sessions.sendRelativeMove(dx * gain, dy * gain);
                }
                return true;
            case MotionEvent.ACTION_DOWN:
            case MotionEvent.ACTION_UP:
                buttons(TouchpadView.buttonMask(event.getButtonState()));
                return true;
            case MotionEvent.ACTION_BUTTON_PRESS:
                buttons(pressedButtons | TouchpadView.buttonMask(event.getActionButton()));
                return true;
            case MotionEvent.ACTION_BUTTON_RELEASE:
                buttons(pressedButtons & ~TouchpadView.buttonMask(event.getActionButton()));
                return true;
            case MotionEvent.ACTION_SCROLL:
                float wheel = event.getAxisValue(MotionEvent.AXIS_VSCROLL);
                if (wheel != 0) scroll(wheel > 0, Math.max(1, Math.min(8,
                        Math.round(Math.abs(wheel) * mouseWheelSpeed))));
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
        if (sessions != null && sessions.attachedTo(this) && KeySyms.forward(event, sessions)) return true;
        return super.dispatchKeyEvent(event);
    }

    @Override public void onDisplayAdded(int displayId) { refreshDisplays(); }
    @Override public void onDisplayChanged(int displayId) { refreshDisplays(); }

    @Override public void onDisplayRemoved(int displayId) {
        if (outputId() == displayId) returnToPad();
        if (inputTestPresentation != null && inputTestPresentation.getDisplay().getDisplayId() == displayId)
            closeInputTest();
        refreshDisplays();
    }

    @Override protected void onDestroy() {
        ui.removeCallbacks(drawFrame);
        if (displayManager != null) displayManager.unregisterDisplayListener(this);
        cancelInput();
        if (sessions != null && sessions.attachedTo(this)) {
            sessions.detach(this);
            if (!isChangingConfigurations()) sessions.disconnect();
        }
        closeInputTest();
        closePresentation();
        image.bitmap = null;
        super.onDestroy();
    }
}
