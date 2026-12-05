package io.github.externalvnc.common;

/** Status of one explicitly requested remote framebuffer change. */
public record RemoteResolution(Phase phase, Size target, Size original) {
    public enum Phase {
        UNAVAILABLE, UNVERIFIED, IDLE, QUEUED, SENDING, WAITING_GEOMETRY, WAITING_BASELINE,
        EFFECTIVE, REJECTED, UNCONFIRMED;

        public boolean pending() {
            return this == QUEUED || this == SENDING || this == WAITING_GEOMETRY || this == WAITING_BASELINE;
        }
    }

    public record Size(int width, int height) { }

    public static RemoteResolution unavailable() { return new RemoteResolution(Phase.UNAVAILABLE, null, null); }
}
