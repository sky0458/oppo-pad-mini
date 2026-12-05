package io.github.externalvnc.common;

/** Identity captured by the producer when a diagnostic record is submitted. */
public record DiagnosticContext(long sessionId, long epoch, long frameGeneration) {
    public static final DiagnosticContext APP = new DiagnosticContext(0, 0, 0);
}
