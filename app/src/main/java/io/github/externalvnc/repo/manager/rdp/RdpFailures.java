package io.github.externalvnc.repo.manager.rdp;

import io.github.externalvnc.common.AuthMode;
import io.github.externalvnc.common.BusinessException;
import io.github.externalvnc.common.BusinessException.Code;

/** Maps the bridge's controlled statuses without exposing native diagnostics or addresses. */
final class RdpFailures {
    // These status values mirror enum rdp_connect_result in rdp_bridge.c.
    private static final int REDIRECT_REJECTED = -6;

    private RdpFailures() { }

    static BusinessException connect(int status) {
        return switch (status) {
            case -2 -> BusinessException.authRejected(AuthMode.AUTO);
            case -3 -> new BusinessException(Code.RDP_CERTIFICATE_REJECTED);
            case -4 -> new BusinessException(Code.RDP_NEGOTIATION_FAILED);
            case REDIRECT_REJECTED -> new BusinessException(Code.RDP_REDIRECTION_REJECTED);
            case -7 -> new BusinessException(Code.RDP_DNS_FAILED);
            case -8 -> new BusinessException(Code.RDP_TCP_FAILED);
            case -9 -> new BusinessException(Code.RDP_TLS_FAILED);
            case -10 -> new BusinessException(Code.RDP_ACCOUNT_POLICY_DENIED);
            case -11 -> new BusinessException(Code.RDP_SESSION_INIT_FAILED);
            case -12 -> new BusinessException(Code.RDP_NLA_UNAVAILABLE);
            case -13 -> new BusinessException(Code.RDP_AUTHENTICATION_FAILED);
            case -14 -> new BusinessException(Code.RDP_GRAPHICS_INIT_FAILED);
            default -> new BusinessException(Code.RDP_CONNECTION_FAILED);
        };
    }

    static BusinessException receive(int status) {
        return new BusinessException(status == REDIRECT_REJECTED ? Code.RDP_REDIRECTION_REJECTED : Code.RDP_CONNECTION_FAILED);
    }

    static String diagnostic(Code code, boolean connected) {
        return "event=RDP_FAILURE phase=" + (connected ? "SESSION" : "CONNECT") + " result=" + code.name();
    }
}
