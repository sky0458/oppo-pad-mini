package io.github.externalvnc.repo.manager.rfb;

import io.github.externalvnc.common.OperationIdentity.SessionIdentity;
import io.github.externalvnc.common.BusinessException;
import io.github.externalvnc.common.BusinessException.Code;
import java.io.DataOutputStream;
import java.util.function.Consumer;
import java.util.function.LongSupplier;
import io.github.externalvnc.common.RemoteResolution;
import io.github.externalvnc.common.ResolutionEvidence;
import io.github.externalvnc.common.ResolutionEvidence.Admission;
import java.io.IOException;
import java.util.function.Predicate;
import java.util.function.Supplier;

/** Binds standard resize requests to the live transport and its serialized writer. */
final class RfbResizeRequests {
    record State(int width, int height, long generation, boolean ready, boolean apple, boolean busy) {
        private static final State BEFORE_HANDSHAKE = new State(0, 0, 0, false, false, false);

        static State from(RfbClient.FrameSize size, boolean ready, boolean apple, boolean busy) {
            return size == null ? BEFORE_HANDSHAKE
                    : new State(size.width(), size.height(), size.generation(), ready, apple, busy);
        }
    }

    private final RfbResolution resolutions;
    private final SessionIdentity session;
    private final boolean diagnostic;
    private final Supplier<State> state;
    private final Predicate<RfbClient.OutboundTask> enqueue;
    private final Object writeLock;
    private final Supplier<DataOutputStream> output;
    private final LongSupplier generation;
    private final Consumer<BusinessException> finish;

    RfbResizeRequests(RfbResolution resolutions, SessionIdentity session, boolean diagnostic, Supplier<State> state,
                      Predicate<RfbClient.OutboundTask> enqueue, Object writeLock, Supplier<DataOutputStream> output,
                      LongSupplier generation, Consumer<BusinessException> finish) {
        this.resolutions = resolutions;
        this.session = session;
        this.diagnostic = diagnostic;
        this.state = state;
        this.enqueue = enqueue;
        this.writeLock = writeLock;
        this.output = output;
        this.generation = generation;
        this.finish = finish;
    }

    boolean requestDesktopResize(int width, int height) {
        State current = state.get();
        return current.ready() && !current.busy() && submit(resolutions.queue(current.generation(),
                current.width(), current.height(), width, height, System.nanoTime()), false);
    }

    boolean restoreDesktopResolution() {
        var original = resolutions.restorable(state.get().generation());
        return original != null && requestDesktopResize(original.width(), original.height());
    }

    RemoteResolution resolution() { return diagnostic ? resolutions.probeStatus() : resolutions.status(); }

    ResolutionEvidence resolutionEvidence() {
        State current = state.get();
        if (!current.ready()) return ResolutionEvidence.disconnected();
        var evidence = resolutions.evidence(current.generation(), current.width(), current.height());
        return new ResolutionEvidence(session, current.generation(), evidence.revision(), current.width(),
                current.height(), evidence.screens(), current.apple(), evidence.observed(),
                admission(evidence.layout(), current.busy()), evidence.serverStatus(), resolution());
    }

    boolean requestProbe(ResolutionEvidence consent, RemoteResolution.Size size) {
        return probe(consent, size, false);
    }

    boolean restoreProbe(ResolutionEvidence consent) {
        var original = resolutions.restorableProbe(consent.frameGeneration());
        return original != null && probe(consent, original, true);
    }

    private Admission admission(Admission layout, boolean busy) {
        if (layout != Admission.READY) return layout;
        if (!diagnostic) return Admission.RELEASE_UNVERIFIED;
        var phase = resolutions.probeStatus().phase();
        if (phase == RemoteResolution.Phase.UNCONFIRMED) return Admission.PREVIOUS_UNCONFIRMED;
        return phase.pending() || busy ? Admission.TRANSPORT_BUSY : Admission.READY;
    }

    private boolean probe(ResolutionEvidence consent, RemoteResolution.Size size, boolean restore) {
        if (!diagnostic || consent.admission() != Admission.READY || !consent.equals(resolutionEvidence())) return false;
        var command = resolutions.queueProbe(consent.layoutRevision(), consent.frameGeneration(), consent.width(),
                consent.height(), size, restore, System.nanoTime());
        return submit(command, true);
    }

    private boolean submit(ResolutionController.Command command, boolean probe) {
        if (command == null) return false;
        boolean queued = enqueue.test(() -> sendResolution(command, probe));
        resolutions.onEnqueued(command, queued);
        return queued;
    }

    void expire(long now) {
        if (resolutions.expire(now)) finish.accept(new BusinessException(Code.TRANSPORT_STALLED));
    }

    private boolean probeBlocked() {
        State current = state.get();
        return !current.ready() || current.busy();
    }

    private void sendResolution(ResolutionController.Command command, boolean probe) throws IOException {
        synchronized (writeLock) {
            if (probe && (probeBlocked())) {
                resolutions.onEnqueued(command, false);
                return;
            }
            if (!resolutions.claim(command, generation.getAsLong(), System.nanoTime())) return;
            AppleDisplayProtocol.writeSetDesktopSize(output.get(), command.size().width(), command.size().height(),
                    command.screen(), command.flags());
        }
        if (resolutions.flushed(command, System.nanoTime())) finish.accept(new BusinessException(Code.TRANSPORT_STALLED));
    }
}
