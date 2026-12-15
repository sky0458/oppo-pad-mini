package io.github.externalvnc.service;

import io.github.externalvnc.common.DiagnosticContext;
import io.github.externalvnc.common.OperationIdentity.SessionIdentity;
import java.util.function.BooleanSupplier;
import java.util.function.Supplier;

/** Qualifies the application's evidence for one foreground episode, not physical scanout. */
final class ForegroundOutputProof {
    static final ForegroundOutputProof NONE = new ForegroundOutputProof(null, null, null, null, null);

    private final SessionRetrySchedule retries;
    private final BooleanSupplier visible;
    private final Supplier<SessionPresentation.Output> output;
    private final FrameSyncCoordinator sync;
    private final SessionIdentity identity;

    ForegroundOutputProof(SessionRetrySchedule retries, BooleanSupplier visible, Supplier<SessionPresentation.Output> output,
                          FrameSyncCoordinator sync, SessionIdentity identity) {
        this.retries = retries;
        this.visible = visible;
        this.output = output;
        this.sync = sync;
        this.identity = identity;
    }

    void drawn(long generation, long revision, long sequence, long now) {
        if (retries == null || !retries.awaitingOutputProof() || !visible.getAsBoolean()) return;
        var bound = output.get();
        if (bound == null || bound.generation() != generation || bound.revision() != revision
                || sync.appliedGeneration() != generation || sequence > sync.appliedSequence()) return;
        retries.recordCurrentOutputProof(new DiagnosticContext(identity.logicalSessionId(), identity.transportEpoch(), generation),
                now, revision, sequence);
    }
}
