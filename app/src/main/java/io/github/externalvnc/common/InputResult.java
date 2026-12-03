package io.github.externalvnc.common;

public enum InputResult {
    ACCEPTED, COALESCED, IGNORED, REJECTED, CLOSED;

    public boolean accepted() { return this == ACCEPTED || this == COALESCED; }
}
