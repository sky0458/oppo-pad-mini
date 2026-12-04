package io.github.externalvnc.common;

/** Local ownership information for one intent in a framebuffer request. */
public record RecoveryRefreshEvent(OperationIdentity identity, RefreshReason reason, Phase phase,
                                   long flushedAtNs, boolean appleResubscribed) {
    public enum Phase { SENDING, FLUSHED, TIMED_OUT, SUPERSEDED, CANCELLED, REJECTED }
}
