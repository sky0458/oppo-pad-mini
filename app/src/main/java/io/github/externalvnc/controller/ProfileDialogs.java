package io.github.externalvnc.controller;

import android.content.Context;
import android.text.InputType;
import android.view.View;
import android.widget.ArrayAdapter;
import android.widget.LinearLayout;
import android.widget.ScrollView;

import androidx.appcompat.app.AlertDialog;

import com.google.android.material.dialog.MaterialAlertDialogBuilder;
import com.google.android.material.materialswitch.MaterialSwitch;
import com.google.android.material.textfield.MaterialAutoCompleteTextView;
import com.google.android.material.textfield.TextInputEditText;
import com.google.android.material.textfield.TextInputLayout;

import java.util.function.Consumer;

import io.github.externalvnc.R;
import io.github.externalvnc.BuildConfig;
import io.github.externalvnc.common.AuthMode;
import io.github.externalvnc.common.BusinessException;
import io.github.externalvnc.common.ConnectionCredentials;
import io.github.externalvnc.common.ConnectionMode;
import io.github.externalvnc.common.ConnectionProfile;
import io.github.externalvnc.common.RdpAccountName;
import io.github.externalvnc.common.RemoteProtocol;

/** Forms emit values on explicit submission. They never load a password into a field. */
final class ProfileDialogs {
    private static final int TEXT = InputType.TYPE_CLASS_TEXT;
    private static final int PASSWORD = TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD;

    interface Save {
        void submit(String name, String host, String port, String username,
                    AuthMode mode, ConnectionMode connectionMode, String password, boolean remember);
    }

    interface ProtocolSave {
        void submit(String name, String host, String port, String username, AuthMode mode,
                    ConnectionMode connectionMode, String password, boolean remember, RemoteProtocol protocol, String pin);
    }

    static void manage(Context context, ConnectionProfile profile, boolean hasPassword,
                       ProtocolSave save, Consumer<AlertDialog> show) {
        SaveRdp rdp = (name, host, port, username, pin, password, remember) ->
                save.submit(name, host, port, username, AuthMode.AUTO, ConnectionMode.DIRECT,
                        password, remember, RemoteProtocol.RDP, pin);
        if (profile != null && profile.protocol == RemoteProtocol.RDP) {
            show.accept(editRdp(context, profile, hasPassword, rdp));
            return;
        }
        if (profile != null && profile.protocol == RemoteProtocol.APPLE_HP) {
            show.accept(new MaterialAlertDialogBuilder(context).setTitle(R.string.profile_apple_hp)
                    .setMessage(R.string.error_apple_hp_unavailable)
                    .setPositiveButton(android.R.string.ok, null).create());
            return;
        }
        AlertDialog editor = edit(context, profile, hasPassword,
                (name, host, port, username, mode, connectionMode, password, remember) ->
                        save.submit(name, host, port, username, mode, connectionMode, password, remember,
                                RemoteProtocol.VNC, ""));
        if (profile == null && BuildConfig.RDP_CANDIDATE) {
            editor.setButton(AlertDialog.BUTTON_NEUTRAL, context.getText(R.string.profile_rdp_add),
                    (dialog, which) -> show.accept(editRdp(context, null, false, rdp)));
        }
        show.accept(editor);
    }

    private ProfileDialogs() { }

    static AlertDialog edit(Context context, ConnectionProfile profile, boolean hasPassword, Save save) {
        LinearLayout fields = form(context);
        Field name = field(fields, R.id.profile_name, R.string.profile_name, TEXT,
                profile == null ? "" : profile.name);

        ConnectionMode[] connectionModes = ConnectionMode.values();
        String[] connectionLabels = new String[connectionModes.length];
        for (int i = 0; i < connectionModes.length; i++)
            connectionLabels[i] = context.getString(Ui.connectionLabel(connectionModes[i]));
        int[] connection = {profile == null ? ConnectionMode.DIRECT.ordinal() : profile.connectionMode.ordinal()};
        MaterialAutoCompleteTextView connectionMenu = dropdown(fields, R.id.connection_mode,
                R.string.profile_connection_mode, connectionLabels, connection[0]);
        Field host = field(fields, R.id.host, R.string.profile_host,
                TEXT | InputType.TYPE_TEXT_VARIATION_URI, profile == null ? "" : profile.host);
        Runnable updateHostHint = () -> host.layout.setHint(context.getString(
                connectionModes[connection[0]] == ConnectionMode.TAILSCALE
                        ? R.string.profile_tailnet_host : R.string.profile_host));
        connectionMenu.setOnItemClickListener((parent, view, position, id) -> {
            connection[0] = position;
            host.layout.setError(null);
            updateHostHint.run();
        });
        updateHostHint.run();

        Field port = field(fields, R.id.port, R.string.profile_port, InputType.TYPE_CLASS_NUMBER,
                profile == null ? "5900" : Integer.toString(profile.port));

        AuthMode[] modes = AuthMode.values();
        String[] labels = new String[modes.length];
        for (int i = 0; i < modes.length; i++) labels[i] = context.getString(Ui.authLabel(modes[i]));
        int[] selection = {profile == null ? AuthMode.AUTO.ordinal() : profile.authMode.ordinal()};
        MaterialAutoCompleteTextView auth = dropdown(fields, R.id.auth_mode, R.string.profile_auth,
                labels, selection[0]);

        Field username = field(fields, R.id.username, R.string.profile_username, TEXT,
                profile == null ? "" : profile.username);
        MaterialSwitch remember = new MaterialSwitch(context);
        remember.setId(R.id.remember_password);
        remember.setText(R.string.remember_password);
        remember.setChecked(hasPassword);
        fields.addView(remember);
        Field password = field(fields, R.id.profile_password, R.string.profile_password, PASSWORD, "");
        Runnable updateFields = () -> {
            AuthMode mode = modes[selection[0]];
            username.layout.setVisibility(mode == AuthMode.VNC_PASSWORD ? View.GONE : View.VISIBLE);
            password.layout.setHint(context.getString(Ui.passwordLabel(mode)));
            password.layout.setVisibility(remember.isChecked() ? View.VISIBLE : View.GONE);
            password.layout.setHelperText(hasPassword ? context.getString(R.string.password_saved_hint) : null);
            if (hasPassword && !remember.isChecked()) remember.setText(R.string.password_removed_hint);
            else remember.setText(R.string.remember_password);
        };
        remember.setOnCheckedChangeListener((view, checked) -> updateFields.run());
        auth.setOnItemClickListener((parent, view, position, id) -> {
            selection[0] = position;
            updateFields.run();
        });
        updateFields.run();

        TextViewError error = new TextViewError(fields);
        AlertDialog dialog = builder(context, fields).setTitle(profile == null ? R.string.profile_add : R.string.profile_edit)
                .setPositiveButton(R.string.profile_save, null)
                .setNegativeButton(android.R.string.cancel, null).create();
        dialog.setOnShowListener(ignored -> dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(view -> {
            host.layout.setError(null);
            port.layout.setError(null);
            error.clear();
            try {
                save.submit(name.value().trim(), host.value().trim(), port.value().trim(), username.value().trim(),
                        modes[selection[0]], connectionModes[connection[0]],
                        remember.isChecked() ? password.value() : "", remember.isChecked());
                dialog.dismiss();
            } catch (BusinessException failure) {
                int message = Ui.failureLabel(failure);
                if (failure.code() == BusinessException.Code.INVALID_PORT) port.error(message);
                else if (failure.code() == BusinessException.Code.TAILNET_ADDRESS_INVALID
                        || (failure.code() == BusinessException.Code.INVALID_PROFILE && host.value().trim().isEmpty()))
                    host.error(message);
                else error.show(message);
            }
        }));
        return dialog;
    }

    interface SaveRdp {
        void submit(String name, String host, String port, String username, String pin, String password,
                    boolean remember);
    }

    static AlertDialog editRdp(Context context, ConnectionProfile profile, boolean hasPassword, SaveRdp save) {
        var fields = new RdpFields(form(context), profile, hasPassword);
        AlertDialog dialog = builder(context, fields.root)
                .setTitle(profile == null ? R.string.profile_rdp_add : R.string.profile_rdp_edit)
                .setPositiveButton(R.string.profile_save, null)
                .setNegativeButton(android.R.string.cancel, null).create();
        dialog.setOnShowListener(ignored -> dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(view -> {
            if (fields.submit(save)) dialog.dismiss();
        }));
        return dialog;
    }

    private static final class RdpFields {
        final LinearLayout root;
        final Field name, host, port, username, pin, password;
        final TextViewError error;
        final MaterialSwitch remember;
        final ConnectionProfile profile;
        final boolean hasPassword;

        RdpFields(LinearLayout root, ConnectionProfile profile, boolean hasPassword) {
            this.root = root;
            this.profile = profile;
            this.hasPassword = hasPassword;
            Context context = root.getContext();
            root.addView(Ui.text(context, context.getText(R.string.profile_rdp_nla),
                    com.google.android.material.R.style.TextAppearance_Material3_BodyMedium));
            name = field(root, R.id.profile_name, R.string.profile_name, TEXT, profile == null ? "" : profile.name);
            host = field(root, R.id.host, R.string.profile_host, TEXT | InputType.TYPE_TEXT_VARIATION_URI,
                    profile == null ? "" : profile.host);
            port = field(root, R.id.port, R.string.profile_port, InputType.TYPE_CLASS_NUMBER,
                    profile == null ? "3389" : Integer.toString(profile.port));
            username = field(root, R.id.username, R.string.profile_rdp_username, TEXT,
                    profile == null ? "" : profile.username);
            username.layout.setHelperText(context.getString(R.string.profile_rdp_account_format));
            pin = field(root, R.id.profile_certificate_pin, R.string.profile_certificate_pin,
                    TEXT | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS, profile == null ? "" : profile.serverCertificateSha256);
            pin.layout.setHelperText(context.getString(R.string.profile_certificate_pin_hint));
            remember = rememberSwitch(context);
            root.addView(remember);
            password = field(root, R.id.profile_password, R.string.profile_rdp_password, PASSWORD, "");
            configurePassword(context);
            error = new TextViewError(root);
        }

        private MaterialSwitch rememberSwitch(Context context) {
            MaterialSwitch control = new MaterialSwitch(context);
            control.setId(R.id.remember_password);
            control.setText(R.string.remember_password);
            control.setChecked(hasPassword);
            return control;
        }

        private void configurePassword(Context context) {
            password.layout.setVisibility(hasPassword ? View.VISIBLE : View.GONE);
            if (hasPassword) password.layout.setHelperText(context.getString(R.string.profile_rdp_credential_warning));
            remember.setOnCheckedChangeListener((view, checked) ->
                    password.layout.setVisibility(checked ? View.VISIBLE : View.GONE));
        }

        boolean submit(SaveRdp save) {
            error.clear();
            if (username.value().trim().isEmpty()) {
                username.error(R.string.auth_rdp_missing_user);
                return false;
            }
            if (!validAccount()) return false;
            String normalized;
            try {
                normalized = ConnectionProfile.normalizeCertificatePin(pin.value());
            } catch (IllegalArgumentException invalid) {
                pin.error(R.string.profile_certificate_pin_invalid);
                return false;
            }
            if (needsNewPassword(normalized)) {
                password.error(R.string.profile_rdp_credential_warning);
                return false;
            }
            return persist(save, normalized);
        }

        private boolean validAccount() {
            try {
                RdpAccountName.parse(username.value().trim());
                return true;
            } catch (BusinessException invalid) {
                username.error(R.string.profile_rdp_account_format);
                return false;
            }
        }

        private boolean needsNewPassword(String normalized) {
            return hasPassword && profile != null && remember.isChecked() && password.value().isEmpty()
                    && (!profile.host.equals(host.value().trim())
                    || !Integer.toString(profile.port).equals(port.value().trim())
                    || !profile.serverCertificateSha256.equals(normalized)
                    || !profile.username.equals(username.value().trim()));
        }

        private boolean persist(SaveRdp save, String normalized) {
            try {
                save.submit(name.value().trim(), host.value().trim(), port.value().trim(),
                        username.value().trim(), normalized, remember.isChecked() ? password.value() : "",
                        remember.isChecked());
                return true;
            } catch (BusinessException failure) {
                error.show(Ui.failureLabel(failure));
                return false;
            }
        }
    }

    static AlertDialog credentials(Context context, ConnectionProfile profile, AuthMode mode,
                                   BusinessException failure, boolean canUseSavedPassword,
                                   Consumer<ConnectionCredentials> connect) {
        LinearLayout fields = form(context);
        boolean rdp = profile.protocol == RemoteProtocol.RDP;
        var labels = CredentialLabels.forProtocol(rdp, mode, failure);
        fields.addView(Ui.text(context, context.getString(R.string.auth_prompt_description,
                profile.name, context.getString(labels.auth())),
                com.google.android.material.R.style.TextAppearance_Material3_TitleSmall));
        fields.addView(Ui.text(context, context.getText(labels.failure()),
                com.google.android.material.R.style.TextAppearance_Material3_BodyMedium));
        Field username = !rdp && mode == AuthMode.VNC_PASSWORD ? null
                : field(fields, R.id.username, labels.username(), TEXT, profile.username);
        Field password = field(fields, R.id.profile_password, labels.password(), PASSWORD, "");
        if (canUseSavedPassword) password.layout.setHelperText(context.getString(R.string.password_saved_hint));

        AlertDialog dialog = builder(context, fields)
                .setTitle(failure.code() == BusinessException.Code.AUTH_REJECTED
                        ? R.string.auth_enter_again : R.string.auth_enter_credentials)
                .setPositiveButton(labels.connect(), null)
                .setNegativeButton(android.R.string.cancel, null).create();
        boolean requiresUsername = rdp || mode.requiresUsername();
        dialog.setOnShowListener(ignored -> dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(view -> {
            ConnectionCredentials entered = enteredCredentials(mode, username, password, labels, requiresUsername, canUseSavedPassword);
            if (entered == null) return;
            dialog.dismiss();
            connect.accept(entered);
        }));
        return dialog;
    }

    private record CredentialLabels(int auth, int failure, int username, int password, int connect,
                                    int missingUsername, int missingPassword) {
        static CredentialLabels forProtocol(boolean rdp, AuthMode mode, BusinessException failure) {
            if (rdp) return new CredentialLabels(R.string.profile_rdp_auth, windowsFailure(failure),
                    R.string.profile_rdp_username, R.string.profile_rdp_password, R.string.connect_rdp,
                    R.string.auth_rdp_missing_user, R.string.auth_rdp_missing_password);
            int missingPassword = switch (mode) {
                case MAC_ACCOUNT, MAC_CBC_COMPAT -> R.string.auth_missing_mac_password;
                case VNC_PASSWORD -> R.string.auth_missing_vnc_password;
                case AUTO -> R.string.error_auth_required;
            };
            return new CredentialLabels(Ui.authLabel(mode), Ui.failureLabel(failure), R.string.profile_username,
                    Ui.passwordLabel(mode), R.string.connect, R.string.auth_missing_user, missingPassword);
        }

        private static int windowsFailure(BusinessException failure) {
            if (failure.code() == BusinessException.Code.AUTH_REJECTED) return R.string.auth_rdp_rejected;
            var missing = failure.missingCredentials();
            if (missing == null) return Ui.failureLabel(failure);
            if (!missing.username) return R.string.auth_rdp_missing_password;
            return missing.password ? R.string.auth_rdp_missing_account : R.string.auth_rdp_missing_user;
        }
    }

    private static ConnectionCredentials enteredCredentials(AuthMode mode, Field username, Field password,
                                                             CredentialLabels labels, boolean requiresUsername,
                                                             boolean canUseSavedPassword) {
        String typedUsername = username == null ? null : username.value().trim();
        if (requiresUsername && username != null && typedUsername.isEmpty()) {
            username.error(labels.missingUsername());
            return null;
        }
        String typedPassword = password.value();
        if (typedPassword.isEmpty() && !canUseSavedPassword) {
            password.error(labels.missingPassword());
            return null;
        }
        return new ConnectionCredentials(mode, typedUsername, typedPassword.isEmpty() ? null : typedPassword);
    }

    private static LinearLayout form(Context context) {
        LinearLayout fields = Ui.column(context);
        int side = Ui.dp(context, 24);
        fields.setPadding(side, Ui.dp(context, 12), side, Ui.dp(context, 4));
        return fields;
    }

    private static MaterialAlertDialogBuilder builder(Context context, LinearLayout fields) {
        ScrollView scroll = new ScrollView(context);
        scroll.addView(fields);
        return new MaterialAlertDialogBuilder(context).setView(scroll);
    }

    private static TextInputLayout inputBox(LinearLayout fields, int hint) {
        Context context = fields.getContext();
        TextInputLayout input = new TextInputLayout(context, null,
                com.google.android.material.R.attr.textInputOutlinedStyle);
        LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(-1, -2);
        params.topMargin = Ui.dp(context, 12);
        input.setHint(context.getString(hint));
        fields.addView(input, params);
        return input;
    }

    private static Field field(LinearLayout fields, int id, int hint, int inputType, String value) {
        TextInputLayout layout = inputBox(fields, hint);
        TextInputEditText input = new TextInputEditText(layout.getContext());
        input.setId(id);
        input.setSingleLine(true);
        input.setInputType(inputType);
        input.setText(value);
        if (inputType == PASSWORD) {
            layout.setEndIconMode(TextInputLayout.END_ICON_PASSWORD_TOGGLE);
            input.setSaveEnabled(false);
            input.setImportantForAutofill(View.IMPORTANT_FOR_AUTOFILL_NO);
        }
        layout.addView(input, new LinearLayout.LayoutParams(-1, -2));
        return new Field(layout, input);
    }

    private static MaterialAutoCompleteTextView dropdown(LinearLayout fields, int id, int hint,
                                                         String[] labels, int selected) {
        TextInputLayout box = inputBox(fields, hint);
        box.setEndIconMode(TextInputLayout.END_ICON_DROPDOWN_MENU);
        MaterialAutoCompleteTextView menu = new MaterialAutoCompleteTextView(box.getContext());
        menu.setId(id);
        menu.setInputType(InputType.TYPE_NULL);
        menu.setAdapter(new ArrayAdapter<>(box.getContext(), android.R.layout.simple_list_item_1, labels));
        menu.setText(labels[selected], false);
        box.addView(menu, new LinearLayout.LayoutParams(-1, -2));
        return menu;
    }

    private record Field(TextInputLayout layout, TextInputEditText input) {
        String value() {
            CharSequence text = input.getText();
            return text == null ? "" : text.toString();
        }
        void error(int message) {
            layout.setError(input.getContext().getText(message));
            input.requestFocus();
        }
    }

    private static final class TextViewError {
        private final android.widget.TextView view;

        TextViewError(LinearLayout fields) {
            Context context = fields.getContext();
            view = Ui.text(context, "", com.google.android.material.R.style.TextAppearance_Material3_BodySmall);
            view.setTextColor(Ui.color(context, androidx.appcompat.R.attr.colorError));
            fields.addView(view);
            clear();
        }

        void clear() { view.setVisibility(View.GONE); }
        void show(int resource) {
            view.setText(resource);
            view.setVisibility(View.VISIBLE);
        }
    }
}
