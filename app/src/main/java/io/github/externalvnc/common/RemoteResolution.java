package io.github.externalvnc.common;

import java.util.List;

/** Status of one explicitly requested remote framebuffer change. */
public record RemoteResolution(Phase phase, Size target, Size original, List<Size> verifiedModes) {
    public RemoteResolution {
        verifiedModes = List.copyOf(verifiedModes);
    }

    public RemoteResolution(Phase phase, Size target, Size original) {
        this(phase, target, original, List.of());
    }

    public boolean canRestore() {
        return phase == Phase.EFFECTIVE && original != null && !original.equals(target);
    }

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
