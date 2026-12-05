package io.github.externalvnc.common;

import java.util.concurrent.TimeUnit;

/** The session submits a command and the transport claims it once before writing. */
public final class DisplaySwitchCommand {
    public static final long QUEUE_TIMEOUT_MS = 2_000;
    public static final long SEND_TIMEOUT_MS = 5_000;

    public enum Phase { QUEUED, SENDING, SENT, CANCELLED, SEND_UNCERTAIN }
    public record WireState(Phase phase, long sinceNs) { }

    private final OperationIdentity identity;
    private final Long displayId;
    private WireState wire;

    public DisplaySwitchCommand(OperationIdentity identity, Long displayId, long nowNs) {
        this.identity = identity;
        this.displayId = displayId;
        wire = new WireState(Phase.QUEUED, nowNs);
    }

    public OperationIdentity identity() { return identity; }
    public Long displayId() { return displayId; }
    public synchronized WireState wire() { return wire; }

    public synchronized boolean mayHaveReachedServer() {
        return switch (wire.phase()) {
            case SENDING, SENT, SEND_UNCERTAIN -> true;
            case QUEUED, CANCELLED -> false;
        };
    }

    public synchronized boolean claim(OperationIdentity.SessionIdentity session, long generation,
                                      long output, long nowNs) {
        if (wire.phase() != Phase.QUEUED) return false;
        if (!identity.session().equals(session) || identity.frame().frameGeneration() != generation
                || (identity.output().outputGeneration() > 0 && identity.output().outputGeneration() != output)
                || elapsed(nowNs, QUEUE_TIMEOUT_MS)) {
            cancelQueued();
            return false;
        }
        wire = new WireState(Phase.SENDING, nowNs);
        return true;
    }

    public synchronized boolean cancelQueued() {
        if (wire.phase() != Phase.QUEUED) return false;
        wire = new WireState(Phase.CANCELLED, wire.sinceNs());
        return true;
    }

    public synchronized boolean flushed(long nowNs) {
        if (wire.phase() != Phase.SENDING) return false;
        if (elapsed(nowNs, SEND_TIMEOUT_MS)) {
            sendUncertain();
            return false;
        }
        wire = new WireState(Phase.SENT, nowNs);
        return true;
    }

    public synchronized boolean sendUncertain() {
        if (wire.phase() != Phase.SENDING) return false;
        wire = new WireState(Phase.SEND_UNCERTAIN, wire.sinceNs());
        return true;
    }

    private boolean elapsed(long nowNs, long timeoutMs) {
        return nowNs - wire.sinceNs() >= TimeUnit.MILLISECONDS.toNanos(timeoutMs);
    }
}
