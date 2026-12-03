package io.github.externalvnc.common;

public enum AuthMode {
    AUTO, MAC_ACCOUNT, MAC_CBC_COMPAT, VNC_PASSWORD;

    public boolean requiresUsername() {
        return this == MAC_ACCOUNT || this == MAC_CBC_COMPAT;
    }

    public void requireCredentials(String username, String password, BusinessException.AuthPhase phase) {
        boolean missingUsername = requiresUsername() && username.trim().isEmpty();
        boolean missingPassword = this != AUTO && password.isEmpty();
        if (missingUsername || missingPassword)
            throw BusinessException.authRequired(this, phase, missingUsername, missingPassword);
    }
}
