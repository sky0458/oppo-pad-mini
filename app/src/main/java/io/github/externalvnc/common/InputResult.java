package io.github.externalvnc.common;

public enum InputResult {
    ACCEPTED, COALESCED, IGNORED, REJECTED, CLOSED;

    public boolean accepted() { return this == ACCEPTED || this == COALESCED; }

    /** An intentionally ignored edge must not fall through to the local OS. */
    public boolean consumed() { return accepted() || this == IGNORED; }
}
