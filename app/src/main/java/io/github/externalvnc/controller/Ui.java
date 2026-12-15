package io.github.externalvnc.controller;

import android.content.Context;
import android.widget.LinearLayout;
import android.widget.TextView;

import com.google.android.material.color.MaterialColors;

import io.github.externalvnc.R;
import io.github.externalvnc.common.AuthMode;
import io.github.externalvnc.common.BusinessException;
import io.github.externalvnc.common.ConnectionMode;
import io.github.externalvnc.common.EndpointFamily;

/** View helpers shared by the management and remote screens. */
final class Ui {
    private Ui() { }

    static int dp(Context context, int value) {
        return Math.round(value * context.getResources().getDisplayMetrics().density);
    }

    static LinearLayout column(Context context) {
        LinearLayout layout = new LinearLayout(context);
        layout.setOrientation(LinearLayout.VERTICAL);
        return layout;
    }

    static TextView text(Context context, CharSequence value, int appearance) {
        TextView text = new TextView(context);
        text.setTextAppearance(appearance);
        text.setText(value);
        return text;
    }

    static int color(Context context, int attribute) {
        return MaterialColors.getColor(context, attribute, 0xff202124);
    }

    static int authLabel(AuthMode mode) {
        return switch (mode) {
            case AUTO -> R.string.auth_auto;
            case MAC_ACCOUNT -> R.string.auth_mac;
            case MAC_CBC_COMPAT -> R.string.auth_mac_cbc;
            case VNC_PASSWORD -> R.string.auth_vnc;
        };
    }

    static int passwordLabel(AuthMode mode) {
        if (mode.requiresUsername()) return R.string.auth_mac_password;
        return mode == AuthMode.VNC_PASSWORD ? R.string.auth_vnc : R.string.profile_password;
    }

    static int connectionLabel(ConnectionMode mode) {
        return switch (mode) {
            case DIRECT -> R.string.connection_direct;
            case TAILSCALE -> R.string.connection_tailscale;
        };
    }

    static int endpointLabel(EndpointFamily family) {
        return family == EndpointFamily.IPV6 ? R.string.endpoint_ipv6 : R.string.endpoint_ipv4;
    }

    static int failureLabel(BusinessException failure) {
        BusinessException.MissingCredentials missing = failure.missingCredentials();
        if (missing != null) return missingCredentialsLabel(missing);
        return switch (failure.code()) {
            case INVALID_PROFILE -> R.string.error_invalid_profile;
            case INVALID_PORT -> R.string.error_invalid_port;
            case PROFILE_SAVE -> R.string.error_profile_save;
            case PROFILE_DELETE -> R.string.error_profile_delete;
            case CREDENTIAL_READ -> R.string.error_credential_read;
            case CREDENTIAL_WRITE -> R.string.error_credential_write;
            case AUTH_REQUIRED -> R.string.error_auth_required;
            case AUTH_UNSUPPORTED -> R.string.error_auth_unsupported;
            case AUTH_REJECTED -> R.string.error_auth_rejected;
            case SESSION_BUSY -> R.string.error_session_busy;
            case CONNECTION_FAILED -> R.string.error_connection_failed;
            case ENCODING_SWITCH_UNCERTAIN -> R.string.encoding_switch_uncertain;
            case APPLE_PUSH_SEND_UNCERTAIN -> R.string.apple_push_send_uncertain;
            case TRANSPORT_STALLED -> R.string.session_frame_stalled;
            case INPUT_BACKLOG -> R.string.error_input_backlog;
            case RECONNECT_EXHAUSTED -> R.string.error_reconnect_exhausted;
            case PROTOCOL_ERROR -> R.string.error_protocol;
            case DISPLAY_FAILED -> R.string.error_display;
            case RENDER_FAILED -> R.string.error_render;
            case FRAMEBUFFER_MEMORY_LIMIT -> R.string.error_framebuffer_memory;
            case LOG_READ -> R.string.error_log_read;
            case LOG_COPY -> R.string.error_log_copy;
            case LOG_EXPORT -> R.string.error_log_export;
            case LOG_CLEAR -> R.string.error_log_clear;
            case INTERNAL_ERROR -> R.string.error_internal;
            default -> remoteConnectionFailure(failure.code());
        };
    }

    private static int remoteConnectionFailure(BusinessException.Code code) {
        return switch (code) {
            case APPLE_HP_UNAVAILABLE -> R.string.error_apple_hp_unavailable;
            case APPLE_HP_ROUTE_UNAVAILABLE -> R.string.error_apple_hp_route_unavailable;
            case APPLE_HP_DNS_FAILED -> R.string.error_apple_hp_dns_failed;
            case TAILNET_ADDRESS_INVALID -> R.string.error_tailnet_address;
            case TAILNET_VPN_UNAVAILABLE -> R.string.error_tailnet_vpn;
            case TAILNET_DNS_FAILED -> R.string.error_tailnet_dns;
            case TAILNET_ROUTE_UNAVAILABLE -> R.string.error_tailnet_route;
            case TAILNET_TCP_FAILED -> R.string.error_tailnet_tcp;
            default -> rdpFailure(code);
        };
    }

    private static int rdpFailure(BusinessException.Code code) {
        return switch (code) {
            case RDP_UNAVAILABLE -> R.string.error_rdp_unavailable;
            case RDP_CERTIFICATE_REJECTED -> R.string.error_rdp_certificate;
            case RDP_BASELINE_UNAVAILABLE -> R.string.error_rdp_baseline;
            case RDP_REDIRECTION_REJECTED -> R.string.error_rdp_redirect;
            case RDP_CONNECTION_FAILED -> R.string.error_rdp_connection;
            case RDP_DNS_FAILED -> R.string.error_rdp_dns;
            case RDP_TCP_FAILED -> R.string.error_rdp_tcp;
            case RDP_TLS_FAILED -> R.string.error_rdp_tls;
            default -> rdpSessionFailure(code);
        };
    }

    private static int rdpSessionFailure(BusinessException.Code code) {
        return switch (code) {
            case RDP_NEGOTIATION_FAILED -> R.string.error_rdp_negotiation;
            case RDP_NLA_UNAVAILABLE -> R.string.error_rdp_nla_unavailable;
            case RDP_AUTHENTICATION_FAILED -> R.string.error_rdp_authentication;
            case RDP_ACCOUNT_POLICY_DENIED -> R.string.error_rdp_account_policy;
            case RDP_ACCOUNT_FORMAT_INVALID -> R.string.profile_rdp_account_format;
            case RDP_SESSION_INIT_FAILED -> R.string.error_rdp_session_init;
            case RDP_GRAPHICS_INIT_FAILED -> R.string.error_rdp_graphics_init;
            default -> R.string.error_internal;
        };
    }

    private static int missingCredentialsLabel(BusinessException.MissingCredentials missing) {
        if (missing.mode == AuthMode.VNC_PASSWORD) return R.string.auth_missing_vnc_password;
        if (!missing.username) return R.string.auth_missing_mac_password;
        return missing.password ? R.string.auth_missing_mac_account : R.string.auth_missing_user;
    }
}
