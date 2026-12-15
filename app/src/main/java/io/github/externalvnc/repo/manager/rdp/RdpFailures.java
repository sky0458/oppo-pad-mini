package io.github.externalvnc.repo.manager.rdp;

import io.github.externalvnc.common.AuthMode;
import io.github.externalvnc.common.BusinessException;
import io.github.externalvnc.common.BusinessException.Code;

/** Maps the bridge's controlled statuses without exposing native diagnostics or addresses. */
final class RdpFailures {
    private static final int REDIRECT_REJECTED = -6;

    private RdpFailures() { }

    static BusinessException connect(int status) {
        return switch (status) {
            case -2 -> BusinessException.authRejected(AuthMode.AUTO);
            case -3 -> new BusinessException(Code.RDP_CERTIFICATE_REJECTED);
            case -4 -> new BusinessException(Code.AUTH_UNSUPPORTED);
            default -> receive(status);
        };
    }

    static BusinessException receive(int status) {
        return new BusinessException(status == REDIRECT_REJECTED ? Code.RDP_REDIRECTION_REJECTED : Code.CONNECTION_FAILED);
    }
}
