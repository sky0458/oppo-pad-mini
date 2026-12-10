package io.github.externalvnc.common;

/** Ages in milliseconds; -1 means the event has not occurred or the operation is inactive. */
public record TransportProgress(long readAgeMs, long protocolAgeMs, long pixelAgeMs,
                                long messageAgeMs, long readBlockedMs, long writeBlockedMs, long writeAgeMs) {
    private static final long RECENT_MS = 5_000;
    public enum Liveness { RECENT_PROTOCOL, READ_PROGRESS, IDLE_UNCONFIRMED, SUSPECTED, PROBE_SENT, STALLED, CLOSED }

    public TransportProgress(long readAgeMs, long protocolAgeMs, long pixelAgeMs,
                             long messageAgeMs, long readBlockedMs, long writeBlockedMs) {
        this(readAgeMs, protocolAgeMs, pixelAgeMs, messageAgeMs, readBlockedMs, writeBlockedMs, -1);
    }

    public Liveness liveness(ConnectionHealth health) {
        return switch (health) {
            case DISCONNECTED -> Liveness.CLOSED;
            case STALLED -> Liveness.STALLED;
            case PROBING -> Liveness.PROBE_SENT;
            case SUSPECTED -> Liveness.SUSPECTED;
            default -> recent(protocolAgeMs) ? Liveness.RECENT_PROTOCOL
                    : recent(readAgeMs) ? Liveness.READ_PROGRESS : Liveness.IDLE_UNCONFIRMED;
        };
    }

    private static boolean recent(long age) { return age >= 0 && age < RECENT_MS; }
}
