package io.github.externalvnc.common;

/** The single Windows identity presented to CredSSP. Stored profile text is not rewritten. */
public final class RdpAccountName {
    private static final int MAX_LENGTH = 1024; // UTF-16 units allowed by the native bridge.
    private final String username;
    private final String domain;

    private RdpAccountName(String username, String domain) {
        this.username = username;
        this.domain = domain;
    }

    public static RdpAccountName parse(String name) {
        if (name == null || name.isBlank() || name.length() > MAX_LENGTH
                || name.chars().anyMatch(Character::isISOControl)) {
            throw invalid();
        }
        int separator = name.indexOf('\\');
        // Match the pinned FreeRDP client's valid inputs: UPNs are not split at '@'.
        if (separator < 0) return new RdpAccountName(name, "");
        String domain = name.substring(0, separator);
        String username = name.substring(separator + 1);
        if (domain.isBlank() || username.isBlank() || username.indexOf('\\') >= 0) throw invalid();
        return new RdpAccountName(username, domain);
    }

    public String username() { return username; }
    public String domain() { return domain; }

    private static BusinessException invalid() {
        return new BusinessException(BusinessException.Code.RDP_ACCOUNT_FORMAT_INVALID);
    }

    @Override public String toString() {
        return "RdpAccountName[redacted]";
    }
}
