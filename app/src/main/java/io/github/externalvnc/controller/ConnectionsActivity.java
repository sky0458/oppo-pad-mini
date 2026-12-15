package io.github.externalvnc.controller;

import android.content.ActivityNotFoundException;
import android.content.Intent;
import android.os.Bundle;
import android.provider.Settings;
import android.text.Editable;
import android.text.InputType;
import android.text.TextWatcher;
import android.view.Gravity;
import android.view.Menu;
import android.view.View;
import android.view.inputmethod.InputMethodManager;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;

import androidx.activity.OnBackPressedCallback;
import androidx.activity.result.ActivityResultLauncher;
import androidx.activity.result.contract.ActivityResultContracts;
import androidx.appcompat.app.AlertDialog;
import androidx.appcompat.app.AppCompatActivity;
import androidx.appcompat.widget.PopupMenu;
import androidx.core.graphics.Insets;
import androidx.core.view.GravityCompat;
import androidx.core.view.ViewCompat;
import androidx.core.view.WindowCompat;
import androidx.core.view.WindowInsetsCompat;
import androidx.drawerlayout.widget.DrawerLayout;
import androidx.recyclerview.widget.LinearLayoutManager;
import androidx.recyclerview.widget.RecyclerView;

import com.google.android.material.appbar.MaterialToolbar;
import com.google.android.material.dialog.MaterialAlertDialogBuilder;
import com.google.android.material.navigation.NavigationView;
import com.google.android.material.progressindicator.CircularProgressIndicator;
import com.google.android.material.textfield.TextInputEditText;
import com.google.android.material.textfield.TextInputLayout;

import java.util.ArrayList;
import java.util.EnumSet;
import java.util.List;
import java.util.Locale;
import java.util.function.Consumer;

import io.github.externalvnc.R;
import io.github.externalvnc.app.AppLog;
import io.github.externalvnc.app.VncApplication;
import io.github.externalvnc.common.AuthMode;
import io.github.externalvnc.common.BusinessException;
import io.github.externalvnc.common.BusinessException.Code;
import io.github.externalvnc.common.ConnectionCredentials;
import io.github.externalvnc.common.ConnectionProfile;
import io.github.externalvnc.common.LogLevel;
import io.github.externalvnc.service.ProfileService;
import io.github.externalvnc.service.SessionService;

/** Management owns saved records and navigation. It observes connection status without desktop frames. */
public class ConnectionsActivity extends AppCompatActivity {
    private static final String PAGE = "managementPage";
    private static final String QUERY = "profileQuery";
    private static final String ATTEMPT = "pendingAttempt";
    private static final String ADD_X = "addX";
    private static final String ADD_Y = "addY";
    private static final String TAILSCALE_PACKAGE = "com.tailscale.ipn";
    private static final EnumSet<Code> OPEN_TAILSCALE_FAILURES =
            EnumSet.of(Code.TAILNET_VPN_UNAVAILABLE, Code.TAILNET_ROUTE_UNAVAILABLE);
    private static final EnumSet<Code> CONNECTION_RETRY_FAILURES = EnumSet.of(
            Code.CONNECTION_FAILED, Code.TAILNET_DNS_FAILED, Code.TAILNET_TCP_FAILED, Code.TRANSPORT_STALLED,
            Code.INPUT_BACKLOG, Code.RECONNECT_EXHAUSTED, Code.RDP_CONNECTION_FAILED, Code.RDP_DNS_FAILED,
            Code.RDP_TCP_FAILED, Code.RDP_TLS_FAILED);

    private ProfileService profiles;
    private SessionService sessions;
    private AppLog diagnostics;
    private FeedbackDialog feedback;
    private DrawerLayout drawer;
    private NavigationView navigation;
    private MaterialToolbar toolbar;
    private FrameLayout content;
    private LinearLayout home;
    private SettingsPanel settingsPage;
    private TextInputEditText search;
    private TextView empty;
    private ConnectionCards cards;
    private DraggableAddButton add;
    private AlertDialog connectionDialog, profileDialog;
    private boolean resumed;
    private int page = R.id.navigation_home;
    private long pendingAttempt, shownFailure;
    private final Consumer<SessionService.Status> stateObserver = this::showAttempt;

    private final ActivityResultLauncher<Intent> viewer = registerForActivityResult(
            new ActivityResultContracts.StartActivityForResult(), result -> {
                if (result.getResultCode() == ViewerActivity.RESULT_CONNECTION_LOST && result.getData() != null) {
                    pendingAttempt = result.getData().getLongExtra(ViewerActivity.EXTRA_SESSION_ID, 0);
                    if (sessions != null) showAttempt(sessions.status());
                }
            });

    @Override protected void onCreate(Bundle state) {
        super.onCreate(state);
        VncApplication app = (VncApplication) getApplication();
        profiles = app.profiles();
        sessions = app.sessions();
        diagnostics = app.diagnostics();
        feedback = new FeedbackDialog(this, state);
        buildLayout();
        if (state != null) {
            pendingAttempt = state.getLong(ATTEMPT);
            search.setText(state.getString(QUERY, ""));
            add.setPosition(state.getFloat(ADD_X, 1f), state.getFloat(ADD_Y, 1f));
            showPage(state.getInt(PAGE, R.id.navigation_home));
        } else showPage(R.id.navigation_home);
        getOnBackPressedDispatcher().addCallback(this, new OnBackPressedCallback(true) {
            @Override public void handleOnBackPressed() {
                if (drawer.isDrawerVisible(GravityCompat.START)) drawer.closeDrawer(GravityCompat.START);
                else if (page == R.id.navigation_settings) showPage(R.id.navigation_home);
                else finish();
            }
        });
    }

    private void buildLayout() {
        WindowCompat.setDecorFitsSystemWindows(getWindow(), false);
        drawer = new DrawerLayout(this);
        drawer.setId(R.id.navigation_drawer);
        drawer.setBackgroundColor(Ui.color(this, com.google.android.material.R.attr.colorSurface));
        LinearLayout shell = Ui.column(this);
        toolbar = new MaterialToolbar(this);
        toolbar.setNavigationIcon(R.drawable.ic_menu);
        toolbar.setNavigationIconTint(Ui.color(this, com.google.android.material.R.attr.colorOnSurface));
        toolbar.setNavigationContentDescription(R.string.navigation_open);
        toolbar.setNavigationOnClickListener(view -> {
            hideSearchKeyboard();
            drawer.openDrawer(GravityCompat.START);
        });
        shell.addView(toolbar, new LinearLayout.LayoutParams(-1, -2));
        content = new FrameLayout(this);
        shell.addView(content, new LinearLayout.LayoutParams(-1, 0, 1));
        drawer.addView(shell, new DrawerLayout.LayoutParams(-1, -1));

        navigation = new NavigationView(this);
        navigation.setId(R.id.navigation_items);
        int group = 1;
        Menu menu = navigation.getMenu();
        menu.add(group, R.id.navigation_home, 0, R.string.navigation_home).setIcon(R.drawable.ic_home);
        menu.add(group, R.id.navigation_settings, 1, R.string.navigation_settings).setIcon(R.drawable.ic_settings);
        menu.setGroupCheckable(group, true, true);
        navigation.setNavigationItemSelectedListener(item -> {
            showPage(item.getItemId());
            drawer.closeDrawer(GravityCompat.START);
            return true;
        });
        drawer.addView(navigation, new DrawerLayout.LayoutParams(Ui.dp(this, 300), -1, GravityCompat.START));

        ViewCompat.setOnApplyWindowInsetsListener(drawer, (view, insets) -> {
            Insets safe = insets.getInsets(WindowInsetsCompat.Type.systemBars() | WindowInsetsCompat.Type.displayCutout());
            Insets keyboard = insets.getInsets(WindowInsetsCompat.Type.ime());
            shell.setPadding(safe.left, safe.top, safe.right, Math.max(safe.bottom, keyboard.bottom));
            navigation.setPadding(safe.left, safe.top, safe.right, safe.bottom);
            return WindowInsetsCompat.CONSUMED;
        });
        setContentView(drawer);
        ViewCompat.requestApplyInsets(drawer);

        home = Ui.column(this);
        home.setFocusableInTouchMode(true);
        home.setPadding(Ui.dp(this, 16), Ui.dp(this, 8), Ui.dp(this, 16), 0);
        TextInputLayout searchBox = new TextInputLayout(this, null,
                com.google.android.material.R.attr.textInputOutlinedStyle);
        searchBox.setHint(getText(R.string.profile_search));
        searchBox.setEndIconMode(TextInputLayout.END_ICON_CLEAR_TEXT);
        search = new TextInputEditText(searchBox.getContext());
        search.setId(R.id.connection_search);
        search.setSingleLine(true);
        search.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
        searchBox.addView(search, new LinearLayout.LayoutParams(-1, -2));
        home.addView(searchBox, new LinearLayout.LayoutParams(-1, -2));

        FrameLayout listBody = new FrameLayout(this);
        LinearLayout.LayoutParams listParams = new LinearLayout.LayoutParams(-1, 0, 1);
        listParams.topMargin = Ui.dp(this, 12);
        home.addView(listBody, listParams);
        RecyclerView list = new RecyclerView(this);
        list.setId(R.id.connection_list);
        list.setLayoutManager(new LinearLayoutManager(this));
        list.setClipToPadding(false);
        list.setPadding(0, 0, 0, Ui.dp(this, 80));
        cards = new ConnectionCards(profile -> connect(profile.id, null), this::showProfileActions);
        list.setAdapter(cards);
        listBody.addView(list, new FrameLayout.LayoutParams(-1, -1));
        empty = Ui.text(this, "", com.google.android.material.R.style.TextAppearance_Material3_BodyLarge);
        empty.setGravity(Gravity.CENTER);
        empty.setPadding(Ui.dp(this, 24), 0, Ui.dp(this, 24), Ui.dp(this, 32));
        listBody.addView(empty, new FrameLayout.LayoutParams(-1, -1));

        add = new DraggableAddButton(this);
        add.setId(R.id.add_connection);
        add.setImageResource(R.drawable.ic_add);
        add.setContentDescription(getText(R.string.profile_add));
        add.setOnClickListener(view -> openProfileEditor(null));
        listBody.addView(add, new FrameLayout.LayoutParams(-2, -2));
        listBody.addOnLayoutChangeListener((view, l, t, r, b, oldL, oldT, oldR, oldB) -> add.position());
        content.addView(home, new FrameLayout.LayoutParams(-1, -1));

        search.addTextChangedListener(new TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int start, int count, int after) { }
            @Override public void onTextChanged(CharSequence s, int start, int before, int count) { refreshProfiles(); }
            @Override public void afterTextChanged(Editable text) { }
        });
    }

    private void showPage(int id) {
        page = id == R.id.navigation_settings ? id : R.id.navigation_home;
        boolean settings = page == R.id.navigation_settings;
        navigation.setCheckedItem(page);
        toolbar.setTitle(settings ? R.string.navigation_settings : R.string.home_title);
        home.setVisibility(settings ? View.GONE : View.VISIBLE);
        if (settings && settingsPage == null) {
            settingsPage = new SettingsPanel(this, profiles.settings(), next -> {
                profiles.saveSettings(next);
                sessions.applyInputSettings(next.input);
            }, this::openAccessibility,
                    () -> startActivity(ViewerActivity.diagnosticsIntent(this)), feedback::show,
                    () -> AboutAppDialog.show(this, ((VncApplication) getApplication()).buildInfo()));
            content.addView(settingsPage, new FrameLayout.LayoutParams(-1, -1));
        }
        if (settings) {
            settingsPage.setAccessibilityStatus(sessions.keyboardFilterEnabled());
        } else {
            if (settingsPage != null) {
                content.removeView(settingsPage);
                settingsPage = null;
            }
            refreshProfiles();
        }
    }

    private void hideSearchKeyboard() {
        if (!search.hasFocus()) return;
        InputMethodManager keyboard = getSystemService(InputMethodManager.class);
        if (keyboard != null) keyboard.hideSoftInputFromWindow(search.getWindowToken(), 0);
        home.requestFocus();
    }

    private void refreshProfiles() {
        List<ConnectionProfile> saved = profiles.list();
        String defaultId = profiles.defaultId();
        CharSequence rawQuery = search.getText();
        String query = rawQuery == null ? "" : rawQuery.toString().trim().toLowerCase(Locale.ROOT);
        List<ConnectionProfile> matches = new ArrayList<>();
        for (ConnectionProfile profile : saved) {
            if (!profile.name.toLowerCase(Locale.ROOT).contains(query)
                    && !profile.host.toLowerCase(Locale.ROOT).contains(query)) continue;
            if (profile.id.equals(defaultId)) matches.add(0, profile);
            else matches.add(profile);
        }
        cards.show(matches, defaultId);
        empty.setText(saved.isEmpty() ? R.string.profile_empty : R.string.profile_no_results);
        empty.setVisibility(matches.isEmpty() ? View.VISIBLE : View.GONE);
    }

    private void showProfileActions(View anchor, ConnectionProfile profile) {
        PopupMenu menu = new PopupMenu(this, anchor);
        menu.getMenu().add(Menu.NONE, R.string.profile_edit, 0, R.string.profile_edit);
        if (!profile.id.equals(profiles.defaultId()))
            menu.getMenu().add(Menu.NONE, R.string.profile_make_default, 1, R.string.profile_make_default);
        menu.getMenu().add(Menu.NONE, R.string.profile_delete, 2, R.string.profile_delete);
        menu.setOnMenuItemClickListener(item -> {
            int action = item.getItemId();
            if (action == R.string.profile_edit) openProfileEditor(profile);
            else if (action == R.string.profile_delete) confirmDelete(profile);
            else {
                try {
                    profiles.makeDefault(profile.id);
                    refreshProfiles();
                } catch (BusinessException error) { report(error); }
            }
            return true;
        });
        menu.show();
    }

    private void openProfileEditor(ConnectionProfile profile) {
        hideSearchKeyboard();
        String id = profile == null ? null : profile.id;
        if (profileDialog != null) profileDialog.dismiss();
        ProfileDialogs.manage(this, profile, id != null && profiles.hasPassword(id),
                (name, host, port, username, mode, connectionMode, password, remember, protocol, pin) -> {
                    try {
                        profiles.save(id, name, host, port, username, mode, connectionMode, password, remember, protocol, pin);
                        refreshProfiles();
                    } catch (BusinessException error) {
                        log(error);
                        throw error;
                    }
                }, editor -> {
                    profileDialog = editor;
                    editor.setOnDismissListener(d -> {
                        if (profileDialog == editor) profileDialog = null;
                    });
                    editor.show();
                });
    }

    private void confirmDelete(ConnectionProfile profile) {
        new MaterialAlertDialogBuilder(this).setTitle(R.string.profile_delete)
                .setMessage(getString(R.string.profile_delete_confirmation, profile.name))
                .setNegativeButton(android.R.string.cancel, null)
                .setPositiveButton(R.string.profile_delete, (dialog, which) -> {
                    try {
                        profiles.delete(profile.id);
                        refreshProfiles();
                    } catch (BusinessException error) { report(error); }
                }).show();
    }

    private void openAccessibility() {
        try { startActivity(new Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)); }
        catch (RuntimeException error) { report(new BusinessException(BusinessException.Code.INTERNAL_ERROR, error)); }
    }

    private void connect(String profileId, ConnectionCredentials credentials) {
        hideSearchKeyboard();
        try {
            pendingAttempt = sessions.start(profileId, credentials);
            showAttempt(sessions.status());
        } catch (BusinessException error) { report(error); }
    }

    private void showAttempt(SessionService.Status status) {
        if (!resumed || isFinishing() || pendingAttempt == 0 || pendingAttempt != status.id()) return;
        switch (status.state()) {
            case CONNECTING, RECONNECT_WAIT, RECONNECTING -> {
                if (connectionDialog == null || !connectionDialog.isShowing()) showProgress(status);
            }
            case CONNECTED -> {
                pendingAttempt = 0;
                dismissConnectionDialog();
                try { profiles.markConnected(status.profileId(), status.connectedAt()); }
                catch (BusinessException error) { report(error); }
                viewer.launch(ViewerActivity.sessionIntent(this, status.id()));
            }
            case FAILED -> {
                if (shownFailure == status.id()) return;
                shownFailure = status.id();
                dismissConnectionDialog();
                showFailure(status);
            }
            case IDLE, DISCONNECTED -> {
                pendingAttempt = 0;
                dismissConnectionDialog();
            }
        }
    }

    private void showProgress(SessionService.Status status) {
        ConnectionProfile profile = profiles.find(status.profileId());
        String title = profile == null ? getString(R.string.session_connecting)
                : getString(R.string.connection_in_progress, profile.name);
        FrameLayout frame = new FrameLayout(this);
        CircularProgressIndicator progress = new CircularProgressIndicator(this);
        progress.setIndeterminate(true);
        frame.addView(progress, new FrameLayout.LayoutParams(-2, -2, Gravity.CENTER));
        frame.setMinimumHeight(Ui.dp(this, 84));
        connectionDialog = new MaterialAlertDialogBuilder(this).setTitle(title).setView(frame)
                .setNegativeButton(android.R.string.cancel, (dialog, which) -> sessions.disconnect())
                .setOnCancelListener(dialog -> sessions.disconnect()).show();
        connectionDialog.setCanceledOnTouchOutside(false);
    }

    private void showFailure(SessionService.Status status) {
        ConnectionProfile profile = profiles.find(status.profileId());
        BusinessException error = status.failure();
        BusinessException.MissingCredentials missing = error.missingCredentials();
        boolean retryCredentials = missing != null || error.code() == BusinessException.Code.AUTH_REJECTED
                || error.code() == BusinessException.Code.CREDENTIAL_READ;
        AlertDialog dialog;
        if (profile != null && retryCredentials) {
            AuthMode mode = error.authenticationMode() == null ? profile.authMode : error.authenticationMode();
            boolean canUseSaved = missing != null && !missing.password && profiles.hasPassword(profile.id);
            dialog = ProfileDialogs.credentials(this, profile, mode, error, canUseSaved,
                    credentials -> connect(profile.id, credentials));
        } else {
            MaterialAlertDialogBuilder builder = new MaterialAlertDialogBuilder(this).setTitle(R.string.connection_error_title)
                    .setMessage(Ui.failureLabel(error)).setNegativeButton(android.R.string.cancel, null);
            if (profile != null) addFailureActions(builder, profile, error.code());
            dialog = builder.create();
        }
        connectionDialog = dialog;
        dialog.setOnDismissListener(d -> {
            if (pendingAttempt == status.id()) pendingAttempt = 0;
            if (connectionDialog == dialog) connectionDialog = null;
        });
        dialog.show();
    }

    private void addFailureActions(MaterialAlertDialogBuilder builder, ConnectionProfile profile, Code code) {
        builder.setNeutralButton(R.string.profile_edit, (d, which) -> openProfileEditor(profile));
        if (OPEN_TAILSCALE_FAILURES.contains(code)) {
            builder.setPositiveButton(R.string.open_tailscale, (d, which) -> openTailscale());
        } else if (CONNECTION_RETRY_FAILURES.contains(code)) {
            builder.setPositiveButton(R.string.connection_retry, (d, which) -> connect(profile.id, null));
        }
    }

    private void openTailscale() {
        Intent launch = getPackageManager().getLaunchIntentForPackage(TAILSCALE_PACKAGE);
        if (launch != null) {
            try {
                startActivity(launch);
                return;
            } catch (ActivityNotFoundException ignored) { }
        }
        Toast.makeText(this, R.string.tailscale_install, Toast.LENGTH_LONG).show();
    }

    private void dismissConnectionDialog() {
        AlertDialog previous = connectionDialog;
        connectionDialog = null;
        if (previous != null) previous.dismiss();
    }

    private void log(BusinessException error) { diagnostics.log(LogLevel.WARN, "PROFILE", AppLog.safeFailure(error)); }

    private void report(BusinessException error) {
        log(error);
        Toast.makeText(this, Ui.failureLabel(error), Toast.LENGTH_LONG).show();
    }

    @Override protected void onStart() {
        super.onStart();
        sessions.observeState(stateObserver);
    }

    @Override protected void onResume() {
        super.onResume();
        resumed = true;
        sessions.setForeground(true);
        if (settingsPage != null) settingsPage.setAccessibilityStatus(sessions.keyboardFilterEnabled());
        refreshProfiles();
        if (pendingAttempt != sessions.id()) pendingAttempt = 0;
        showAttempt(sessions.status());
    }

    @Override protected void onPause() {
        resumed = false;
        sessions.setForeground(false);
        super.onPause();
    }

    @Override protected void onStop() {
        sessions.stopObservingState(stateObserver);
        super.onStop();
    }

    @Override protected void onSaveInstanceState(Bundle state) {
        super.onSaveInstanceState(state);
        feedback.save(state);
        state.putInt(PAGE, page);
        CharSequence rawQuery = search.getText();
        state.putString(QUERY, rawQuery == null ? "" : rawQuery.toString());
        state.putLong(ATTEMPT, pendingAttempt);
        state.putFloat(ADD_X, add.horizontal());
        state.putFloat(ADD_Y, add.vertical());
    }

    @Override protected void onDestroy() {
        if (isFinishing() && pendingAttempt != 0 && sessions.id() == pendingAttempt)
            sessions.disconnectWithReason(io.github.externalvnc.common.TransportCloseReason.LIFECYCLE);
        dismissConnectionDialog();
        if (profileDialog != null) profileDialog.dismiss();
        super.onDestroy();
    }
}
