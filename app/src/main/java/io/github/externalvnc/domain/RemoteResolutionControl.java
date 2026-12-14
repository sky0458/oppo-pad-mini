package io.github.externalvnc.domain;

import io.github.externalvnc.common.RemoteResolution.Size;
import io.github.externalvnc.common.ResolutionEvidence;
import io.github.externalvnc.common.QualifiedResolution;
import io.github.externalvnc.repo.RemoteConnection;
import java.util.function.Supplier;

/** Provides resolution evidence and consent-bound probes for the current authenticated transport. */
public final class RemoteResolutionControl {
    private final Supplier<RemoteConnection> transport;

    RemoteResolutionControl(Supplier<RemoteConnection> transport) { this.transport = transport; }

    public QualifiedResolution qualified() {
        RemoteConnection current = transport.get();
        return current == null ? QualifiedResolution.UNAVAILABLE : current.qualifiedResolution();
    }

    public ResolutionEvidence evidence() {
        RemoteConnection current = transport.get();
        return current == null ? ResolutionEvidence.disconnected() : current.resolutionEvidence();
    }

    public boolean probe(ResolutionEvidence consent, Size target) {
        RemoteConnection current = transport.get();
        return current != null && current.requestResolutionProbe(consent, target);
    }

    public boolean restore(ResolutionEvidence consent) {
        RemoteConnection current = transport.get();
        return current != null && current.restoreResolutionProbe(consent);
    }
}
