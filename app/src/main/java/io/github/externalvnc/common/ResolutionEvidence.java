package io.github.externalvnc.common;

/** Current transport's standard resize evidence, and the identity to which consent is bound. */
public record ResolutionEvidence(OperationIdentity.SessionIdentity session, long frameGeneration,
                                 long layoutRevision, int width, int height, int screenCount,
                                 boolean apple, boolean extendedObserved, Admission admission,
                                 int serverStatus, RemoteResolution transaction) {
    public enum Admission {
        DISCONNECTED, RELEASE_UNVERIFIED, EXTENDED_UNOBSERVED, STALE_LAYOUT,
        SINGLE_SCREEN_REQUIRED, TRANSPORT_BUSY, PREVIOUS_UNCONFIRMED, READY
    }

    public static ResolutionEvidence disconnected() {
        return new ResolutionEvidence(null, 0, 0, 0, 0, 0, false, false, Admission.DISCONNECTED,
                -1, RemoteResolution.unavailable());
    }
}
