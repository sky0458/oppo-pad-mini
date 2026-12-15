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
        assertEquals(Code.RDP_NEGOTIATION_FAILED, RdpFailures.connect(-4).code());
        assertEquals(Code.RDP_CONNECTION_FAILED, RdpFailures.connect(-5).code());
        assertEquals(Code.RDP_CONNECTION_FAILED, RdpFailures.receive(-1).code());
    }

    @Test public void connectionReportsPreserveTheProvenFailureStage() {
        assertEquals(Code.RDP_DNS_FAILED, RdpFailures.connect(-7).code());
        assertEquals(Code.RDP_TCP_FAILED, RdpFailures.connect(-8).code());
        assertEquals(Code.RDP_TLS_FAILED, RdpFailures.connect(-9).code());
        assertEquals(Code.RDP_ACCOUNT_POLICY_DENIED, RdpFailures.connect(-10).code());
        assertEquals(Code.RDP_SESSION_INIT_FAILED, RdpFailures.connect(-11).code());
        assertEquals(Code.RDP_NLA_UNAVAILABLE, RdpFailures.connect(-12).code());
        assertEquals(Code.RDP_AUTHENTICATION_FAILED, RdpFailures.connect(-13).code());
        assertEquals(Code.RDP_GRAPHICS_INIT_FAILED, RdpFailures.connect(-14).code());
        assertEquals(Code.RDP_CONNECTION_FAILED, RdpFailures.connect(-42).code());
        assertEquals(Code.RDP_CONNECTION_FAILED, RdpFailures.receive(-8).code());
    }

    @Test public void exportUsesFixedLabelsAndSeparatesFailureBeforeAndAfterConnect() {
        assertEquals("event=RDP_FAILURE phase=CONNECT result=RDP_CERTIFICATE_REJECTED",
                RdpFailures.diagnostic(RdpFailures.connect(-3).code(), false));
        assertEquals("event=RDP_FAILURE phase=SESSION result=RDP_CONNECTION_FAILED",
                RdpFailures.diagnostic(RdpFailures.receive(-1).code(), true));
    }
}
