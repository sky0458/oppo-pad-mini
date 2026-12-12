package io.github.externalvnc.common;

/** A single presentation flight advanced on its owning worker.
 * The scheduler owns Lease release, including on failure.
 * abandon is only a quarantine notification, never a foreign-thread GPU call. */
public interface PresentationContinuation {
    enum Step { PROGRESS, BUSY, APPLIED, FAILED }
    Step advance();
    void cancel();
    void abandon();
}
