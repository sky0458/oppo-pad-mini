package io.github.externalvnc.common;

/** A single presentation flight advanced on its owning worker.
 * The scheduler owns Lease release, including on failure.
 * abandon is only a quarantine notification, never a foreign-thread GPU call. */
public interface PresentationContinuation {
    enum Step { ATTACHED, PROGRESS, BUSY, APPLIED, FAILED }
    Step advance();
    /** Unconfirmed result or deadline/driver failure while still current. */
    void cancel();
    /** An intentional identity or scheduler reset, not a backend failure.
     * The old producer must still be retired before any fresh producer opens. */
    void invalidate();
    void abandon();
}
