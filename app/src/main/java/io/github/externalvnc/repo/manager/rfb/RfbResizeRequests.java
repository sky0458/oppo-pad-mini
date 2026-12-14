package io.github.externalvnc.repo.manager.rfb;

import io.github.externalvnc.common.OperationIdentity.SessionIdentity;
import io.github.externalvnc.common.BusinessException;
import io.github.externalvnc.common.BusinessException.Code;
import java.io.DataOutputStream;
import java.util.function.Consumer;
import java.util.function.LongSupplier;
import io.github.externalvnc.common.RemoteResolution;
import io.github.externalvnc.common.QualifiedResolution;
import io.github.externalvnc.common.ResolutionQualification;
import io.github.externalvnc.common.RemoteResolution.Size;
import io.github.externalvnc.common.ResolutionEvidence;
import io.github.externalvnc.common.ResolutionEvidence.Admission;
import java.io.IOException;
import java.util.function.Predicate;
import java.util.function.Supplier;

/** Binds standard resize requests to the live transport and its serialized writer. */
final class RfbResizeRequests implements QualifiedResolution {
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
    private final String endpointKey;
    private ResolutionQualification candidateProof, verifiedProof;
    private volatile ResolutionQualification activeProof;

    RfbResizeRequests(RfbResolution resolutions, SessionIdentity session, boolean diagnostic, Supplier<State> state,
                      Predicate<RfbClient.OutboundTask> enqueue, Object writeLock, Supplier<DataOutputStream> output,
                      LongSupplier generation, Consumer<BusinessException> finish, String endpointKey) {
        this.resolutions = resolutions;
        this.session = session;
        this.diagnostic = diagnostic;
        this.state = state;
        this.enqueue = enqueue;
        this.writeLock = writeLock;
        this.output = output;
        this.generation = generation;
        this.finish = finish;
        this.endpointKey = endpointKey;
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

    RemoteResolution resolution() { return diagnostic || activeProof != null ? resolutions.probeStatus() : resolutions.status(); }

    ResolutionEvidence resolutionEvidence() {
        State current = state.get();
        if (!current.ready()) return ResolutionEvidence.disconnected();
        var evidence = resolutions.evidence(current.generation(), current.width(), current.height());
        return new ResolutionEvidence(session, current.generation(), evidence.revision(), current.width(),
                current.height(), evidence.screens(), current.apple(), evidence.observed(),
                admission(evidence.layout(), current.busy()), evidence.serverStatus(), resolution());
    }

    synchronized boolean requestProbe(ResolutionEvidence consent, RemoteResolution.Size size) {
        acceptRestoredProof();
        return probe(consent, size, false);
    }

    synchronized boolean restoreProbe(ResolutionEvidence consent) {
        if (consent == null) return false;
        var original = resolutions.restorableProbe(consent.frameGeneration());
        var tested = resolutions.probeStatus().target();
        var key = resolutions.layoutKey(consent.frameGeneration(), consent.width(), consent.height());
        if (original == null || !probe(consent, original, true)) return false;
        int mode = ResolutionQualification.mode(tested);
        candidateProof = key != null && mode != 0 && ResolutionQualification.smaller(tested, original)
                ? new ResolutionQualification(endpointKey, consent.apple(), key.screen(), key.flags(), original, mode)
                : null;
        return true;
    }

    @Override public synchronized String exportProof() {
        if (!diagnostic) return null;
        acceptRestoredProof();
        return verifiedProof != null && validLayout(verifiedProof, state.get()) ? verifiedProof.encode() : null;
    }

    private void acceptRestoredProof() {
        var candidate = candidateProof;
        var status = resolutions.probeStatus();
        if (candidate == null || status.phase() != RemoteResolution.Phase.EFFECTIVE
                || !candidate.original().equals(status.target())) return;
        var current = state.get();
        if (!validLayout(candidate, current)) return;
        int modes = sameDisplay(candidate, verifiedProof) ? candidate.modes() | verifiedProof.modes() : candidate.modes();
        verifiedProof = new ResolutionQualification(endpointKey, candidate.apple(), candidate.screen(),
                candidate.flags(), candidate.original(), modes);
        candidateProof = null;
    }

    private static boolean sameDisplay(ResolutionQualification a, ResolutionQualification b) {
        return b != null && a.apple() == b.apple() && a.screen() == b.screen()
                && a.flags() == b.flags() && a.original().equals(b.original());
    }

    private boolean validLayout(ResolutionQualification proof, State current) {
        var key = resolutions.layoutKey(current.generation(), current.width(), current.height());
        return current.ready() && proof.apple() == current.apple() && key != null
                && key.screen() == proof.screen() && key.flags() == proof.flags();
    }

    @Override public boolean enable(ResolutionQualification proof) {
        var current = state.get();
        if (diagnostic || proof == null || !endpointKey.equals(proof.endpoint())
                || !validLayout(proof, current) || current.busy()) return false;
        if (proof.original().width() != current.width() || proof.original().height() != current.height()) return false;
        var phase = resolutions.probeStatus().phase();
        if (phase.pending() || phase == RemoteResolution.Phase.UNCONFIRMED || phase == RemoteResolution.Phase.REJECTED) return false;
        activeProof = proof;
        return true;
    }

    @Override public boolean change(boolean lower, boolean restoreOriginal) {
        var proof = activeProof;
        var current = state.get();
        if (proof == null || current.busy() || !validLayout(proof, current)) return false;
        var from = new Size(current.width(), current.height());
        var to = restoreOriginal ? proof.original() : proof.step(from, lower);
        return to != null && submit(resolutions.queueQualified(proof, current.generation(), from, to,
                System.nanoTime()), true);
    }

    @Override public RemoteResolution status() {
        return activeProof == null ? RemoteResolution.unavailable() : resolutions.probeStatus();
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
