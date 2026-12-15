package io.github.externalvnc.repo.manager.rdp;

import static org.junit.Assert.assertEquals;

import io.github.externalvnc.common.BusinessException.Code;
import org.junit.Test;

public class RdpFailuresTest {
    @Test public void redirectedServerCannotLookLikeAnAuthenticationRetry() {
        assertEquals(Code.RDP_REDIRECTION_REJECTED, RdpFailures.connect(-6).code());
        assertEquals(Code.RDP_REDIRECTION_REJECTED, RdpFailures.receive(-6).code());
        assertEquals(Code.AUTH_REJECTED, RdpFailures.connect(-2).code());
        assertEquals(Code.RDP_CERTIFICATE_REJECTED, RdpFailures.connect(-3).code());
        assertEquals(Code.AUTH_UNSUPPORTED, RdpFailures.connect(-4).code());
        assertEquals(Code.CONNECTION_FAILED, RdpFailures.connect(-5).code());
        assertEquals(Code.CONNECTION_FAILED, RdpFailures.receive(-1).code());
    }
}
