package io.github.externalvnc.common;

/** An operation failure identified by a stable code, with an optional internal cause. */
public final class BusinessException extends RuntimeException {
    public enum Code {
        INVALID_PROFILE, INVALID_PORT, PROFILE_SAVE, PROFILE_DELETE, CREDENTIAL_READ,
        CREDENTIAL_WRITE, AUTH_REQUIRED, AUTH_UNSUPPORTED, AUTH_REJECTED,
        SESSION_BUSY, CONNECTION_FAILED, TRANSPORT_STALLED, INPUT_BACKLOG, RECONNECT_EXHAUSTED, TAILNET_ADDRESS_INVALID, TAILNET_VPN_UNAVAILABLE,
        TAILNET_DNS_FAILED, TAILNET_ROUTE_UNAVAILABLE, TAILNET_TCP_FAILED, PROTOCOL_ERROR,
        DISPLAY_FAILED, RENDER_FAILED,
        LOG_READ, LOG_COPY, LOG_EXPORT, INTERNAL_ERROR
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

    private final Code code;
    private final MissingCredentials missingCredentials;
    private final AuthMode authenticationMode;

    public BusinessException(Code code) {
        this(code, null);
    }

    public BusinessException(Code code, Throwable cause) {
        this(code, cause, null, null);
    }

    private BusinessException(Code code, Throwable cause, MissingCredentials missingCredentials,
                              AuthMode authenticationMode) {
        super(code.name(), cause);
        this.code = code;
        this.missingCredentials = missingCredentials;
        this.authenticationMode = authenticationMode;
    }

    public static BusinessException authRequired(AuthMode mode, AuthPhase phase,
                                                  boolean username, boolean password) {
        return new BusinessException(Code.AUTH_REQUIRED, null,
                new MissingCredentials(mode, phase, username, password), mode);
    }

    public static BusinessException authRejected(AuthMode mode) {
        return new BusinessException(Code.AUTH_REJECTED, null, null, mode);
    }

    public AuthMode authenticationMode() { return authenticationMode; }

    public MissingCredentials missingCredentials() { return missingCredentials; }

    public Code code() {
        return code;
    }
}
