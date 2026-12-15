package io.github.externalvnc.common;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertThrows;

import org.junit.Test;

public class RdpAccountNameTest {
    @Test public void aBareUsernameAndAnUpnLeaveDomainEmptyWithoutRewriting() {
        assertIdentity("local user", "local user", "");
        assertIdentity("User@LAB.example", "User@LAB.example", "");
    }

    @Test public void anExplicitDomainIsSeparateAndNotAnotherAttempt() {
        assertIdentity("LAB\\测试用户", "测试用户", "LAB");
        assertIdentity(".\\local", "local", ".");
        assertIdentity("MicrosoftAccount\\user@example.com", "user@example.com", "MicrosoftAccount");
        assertEquals("RdpAccountName[redacted]", RdpAccountName.parse("LAB\\example").toString());
    }

    @Test public void emptyMalformedAndOversizedFieldsFailWithoutEchoingInput() {
        String[] invalid = {null, "", " ", "\\user", "LAB\\", "LAB\\ ", " \\user",
                "LAB\\user\\other", "user\0tail", "user\nnext", "n".repeat(1025)};
        for (String name : invalid) {
            var failure = assertThrows(BusinessException.class, () -> RdpAccountName.parse(name));
            assertEquals(BusinessException.Code.RDP_ACCOUNT_FORMAT_INVALID, failure.code());
            assertEquals("RDP_ACCOUNT_FORMAT_INVALID", failure.getMessage());
        }
        assertIdentity("n".repeat(1024), "n".repeat(1024), "");
    }

    private static void assertIdentity(String input, String username, String domain) {
        var identity = RdpAccountName.parse(input);
        assertEquals(username, identity.username());
        assertEquals(domain, identity.domain());
    }
}
