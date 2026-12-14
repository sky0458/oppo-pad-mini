package io.github.externalvnc.common;

/** Opt-in standard resize for a diagnostic-verified endpoint and display. */
public interface QualifiedResolution {
    QualifiedResolution UNAVAILABLE = new QualifiedResolution() { };

    default String exportProof() { return null; }
    default boolean enable(ResolutionQualification proof) { return false; }
    default boolean change(boolean lower, boolean restoreOriginal) { return false; }
    default RemoteResolution status() { return RemoteResolution.unavailable(); }
}
