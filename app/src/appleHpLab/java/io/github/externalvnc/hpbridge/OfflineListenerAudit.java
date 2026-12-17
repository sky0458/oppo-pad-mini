// SPDX-License-Identifier: GPL-3.0-or-later
package io.github.externalvnc.hpbridge;

/** Observations only. No method returns authority to release or reveal a frame. */
final class OfflineListenerAudit {
    static final int LISTENER = 1, AFTER_A = 2, AFTER_B = 4;
    static final int WRONG_OWNER = 1, WRONG_CODEC = 2, WRONG_PUBLICATION = 4;
    static final int WRONG_TARGET = 8, DETACHED = 16, INACTIVE = 32, WRONG_LOOPER = 64;

    enum Pts { UNRELEASED, A, B, OTHER }

    // Captured at creation of the fixture attempt, never attributed to another attempt.
    static final class Attempt {
        private int noncurrentEntries;

        synchronized void noncurrent() { noncurrentEntries = increment(noncurrentEntries); }
        synchronized int count() { return noncurrentEntries; }
    }

    private final Attempt attempt;
    private final int[] ptsCounts = new int[Pts.values().length];
    private int requested, posted, ran, timely, stalePulse;
    private int entered, eligible, gateMask, expired, firstAtZero = -1, firstCodecAtZero = -1;

    OfflineListenerAudit(Attempt attempt) { this.attempt = attempt; }

    synchronized void posted(int phase, boolean accepted) {
        requested |= phase;
        if (accepted) posted |= phase;
    }

    synchronized void ran(int phase, boolean current, boolean withinBudget) {
        ran |= phase;
        if (current && withinBudget) timely |= phase;
        if (!current) stalePulse |= phase;
    }

    synchronized void firstReleased(boolean zero, boolean codecZero) {
        firstAtZero = zero ? 1 : 0;
        firstCodecAtZero = codecZero ? 1 : 0;
    }

    synchronized void entry(int observedGates, Pts relation, boolean outsidePairBudget) {
        entered = increment(entered);
        gateMask |= observedGates;
        ptsCounts[relation.ordinal()] = increment(ptsCounts[relation.ordinal()]);
        if (outsidePairBudget) expired = increment(expired);
        if ((observedGates & (WRONG_OWNER | WRONG_PUBLICATION)) != 0) attempt.noncurrent();
    }

    synchronized void passedExistingGuards() { eligible = increment(eligible); }

    synchronized String summary() {
        return "listenerRaw=" + entered + " listenerEligible=" + eligible + " listenerGateMask=" + gateMask
                + " listenerRawA=" + ptsCounts[Pts.A.ordinal()] + " listenerRawB=" + ptsCounts[Pts.B.ordinal()]
                + " listenerRawOther=" + ptsCounts[Pts.OTHER.ordinal()]
                + " listenerRawUnreleased=" + ptsCounts[Pts.UNRELEASED.ordinal()]
                + " listenerRawAfterDeadline=" + expired + " listenerAZero=" + firstAtZero
                + " listenerACodecZero=" + firstCodecAtZero
                + " listenerAttemptNoncurrent=" + attempt.count()
                + " listenerPulseRequest=" + requested + " listenerPulseAccepted=" + posted
                + " listenerPulseRan=" + ran + " listenerPulseTimely=" + timely
                + " listenerPulseStale=" + stalePulse;
    }

    private static int increment(int n) { return Math.min(255, n + 1); }
}
