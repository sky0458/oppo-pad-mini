package io.github.externalvnc.common;

/** An operation failure identified by a stable code, with an optional internal cause. */
public final class BusinessException extends RuntimeException {
    public enum Code {
        INVALID_PROFILE, INVALID_PORT, PROFILE_SAVE, PROFILE_DELETE, CREDENTIAL_READ,
        CREDENTIAL_WRITE, AUTH_REQUIRED, AUTH_UNSUPPORTED, AUTH_REJECTED, RDP_UNAVAILABLE, RDP_CERTIFICATE_REJECTED,
        RDP_BASELINE_UNAVAILABLE, RDP_REDIRECTION_REJECTED, RDP_CONNECTION_FAILED, RDP_DNS_FAILED, RDP_TCP_FAILED,
        RDP_TLS_FAILED, RDP_NEGOTIATION_FAILED, RDP_NLA_UNAVAILABLE, RDP_AUTHENTICATION_FAILED,
        RDP_ACCOUNT_POLICY_DENIED, RDP_SESSION_INIT_FAILED, RDP_GRAPHICS_INIT_FAILED, RDP_ACCOUNT_FORMAT_INVALID,
        APPLE_HP_UNAVAILABLE, APPLE_HP_ROUTE_UNAVAILABLE, APPLE_HP_DNS_FAILED,
        SESSION_BUSY, CONNECTION_FAILED, TRANSPORT_STALLED, INPUT_BACKLOG, RECONNECT_EXHAUSTED, TAILNET_ADDRESS_INVALID, TAILNET_VPN_UNAVAILABLE,
        TAILNET_DNS_FAILED, TAILNET_ROUTE_UNAVAILABLE, TAILNET_TCP_FAILED, PROTOCOL_ERROR, ENCODING_SWITCH_UNCERTAIN,
        APPLE_PUSH_SEND_UNCERTAIN, DISPLAY_FAILED, RENDER_FAILED, FRAMEBUFFER_MEMORY_LIMIT,
        LOG_READ, LOG_COPY, LOG_EXPORT, LOG_CLEAR, INTERNAL_ERROR
    }

    public enum AuthPhase { PREFLIGHT, NEGOTIATION }

    public static final class MissingCredentials {
        public final AuthMode mode;
        public final AuthPhase phase;
        public final boolean username, password;

        private MissingCredentials(AuthMode mode, AuthPhase phase, boolean username, boolean password) {
            this.mode = mode;
            this.phase = phase;
            this.username = username;
            this.password = password;
        }
    }

    public static final class EncodingFailure {
        public final int encodingId;
        public final String reason;

        private EncodingFailure(int encodingId, String reason) {
            this.encodingId = encodingId;
            this.reason = reason == null ? "UNKNOWN" : reason;
        }
    }

    private final Code code;
    private final MissingCredentials missingCredentials;
    private final AuthMode authenticationMode;
    private final EncodingFailure encodingFailure;

    public BusinessException(Code code) {
        this(code, null);
    }

    public BusinessException(Code code, Throwable cause) {
        this(code, cause, null, null, null);
    }

    private BusinessException(Code code, Throwable cause, MissingCredentials missingCredentials,
                              AuthMode authenticationMode, EncodingFailure encodingFailure) {
        super(code.name(), cause);
        this.code = code;
        this.missingCredentials = missingCredentials;
        this.authenticationMode = authenticationMode;
        this.encodingFailure = encodingFailure;
    }

    public static BusinessException authRequired(AuthMode mode, AuthPhase phase,
                                                  boolean username, boolean password) {
        return new BusinessException(Code.AUTH_REQUIRED, null,
                new MissingCredentials(mode, phase, username, password), mode, null);
    }

    public static BusinessException authRejected(AuthMode mode) {
        return new BusinessException(Code.AUTH_REJECTED, null, null, mode, null);
    }

    public static BusinessException encodingFailure(int encodingId, String reason, Throwable cause) {
        return new BusinessException(Code.PROTOCOL_ERROR, cause, null, null,
                new EncodingFailure(encodingId, reason));
    }

    public AuthMode authenticationMode() { return authenticationMode; }

    public MissingCredentials missingCredentials() { return missingCredentials; }

    public EncodingFailure encodingFailure() { return encodingFailure; }

    public Code code() {
        return code;
    }
}
