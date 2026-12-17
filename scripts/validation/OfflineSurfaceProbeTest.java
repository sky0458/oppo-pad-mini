// SPDX-License-Identifier: GPL-3.0-or-later
package io.github.externalvnc.hpbridge;

/** The state holder used by real HpSurfacePlayer; no Android platform substitution. */
final class OfflineSurfaceProbeTest {
    private static final int MARKER = OfflineSurfaceProbe.OWN_MARKER;

    public static void main(String[] args) {
        needsActualSubmitAndExactOwnerBeforeRelease();
        holdsAWhileBHasNotEarnedRelease();
        soleACallbackPreventsB();
        lateAAndCurrentBDoNotShareEvidence();
        rejectsWrongOrDuplicateRenderReceipt();
        sameTagMustBracketTheReadback();
        unchangedAbsoluteReceiptBudget();
        refusesReplayAndAThirdRelease();
        System.out.println("Offline Surface pair: 8 production state-holder host cases passed; no Android hardware exercised");
    }

    private static void needsActualSubmitAndExactOwnerBeforeRelease() {
        var p = new OfflineSurfaceProbe();
        var q = new OfflineSurfaceProbe();
        check(p.propose(0, 300, 10, 2000) == null);
        p.observeSubmission(0, 5);
        check(p.propose(0, 0, 10, 2000) == null);
        var a = required(p.propose(0, 300, 10, 2000));
        check(a.consumedFirst() == 0);
        check(!q.released(a, 7, 11));
        check(!p.released(a, 0, 11));
        check(p.snapshot(11) == null);
        check(p.released(a, 7, 11));
        check(p.snapshot(11).first().nativeTicket() == 7);
    }

    private static void holdsAWhileBHasNotEarnedRelease() {
        var p = new OfflineSurfaceProbe();
        var a = release(p, 0, 700, 12, 5, 10);
        p.observeSubmission(33_333, 40);
        check(!p.canTakeOutput(50));
        check(p.propose(33_333, 800, 50, 1000) == null);
        a.sample().mark(MARKER);
        check(p.canTakeOutput(50));
        check(p.propose(0, 900, 50, 1000) == null);
        check(p.propose(33_333, 700, 50, 1000) == null);
        check(required(p.propose(33_333, 800, 50, 1000)).consumedFirst() == 12);
    }

    private static void soleACallbackPreventsB() {
        var p = new OfflineSurfaceProbe();
        var a = release(p, 0, 700, 12, 5, 10);
        check(p.rendered(a, 12, 11));
        check(!p.authorizes(a.sample(), 12, 12, 12));
        a.sample().mark(MARKER);
        check(p.authorizes(a.sample(), 12, 12, 12));
        p.observeSubmission(33_333, 20);
        check(p.propose(33_333, 801, 21, 1000) == null);
    }

    private static void lateAAndCurrentBDoNotShareEvidence() {
        var p = new OfflineSurfaceProbe();
        var a = release(p, 0, 700, 12, 5, 10);
        a.sample().mark(MARKER);
        var b = release(p, 33_333, 800, 14, 23, 24);
        check(p.callbackSubject(0, 25) == a);
        check(p.callbackSubject(33_333, 25) == null);
        check(p.rendered(a, 12, 25));
        check(!p.authorizes(a.sample(), 12, 12, 26));
        check(!p.authorizes(b.sample(), 12, 14, 26));
        b.sample().mark(MARKER);
        check(p.authorizes(b.sample(), 12, 14, 27));
        check(!p.authorizes(b.sample(), 12, 12, 27));
        check(!p.authorizes(b.sample(), 14, 14, 27));
    }

    private static void rejectsWrongOrDuplicateRenderReceipt() {
        var p = new OfflineSurfaceProbe();
        var q = new OfflineSurfaceProbe();
        var a = release(p, 33_333, 700, 12, 5, 10);
        var other = release(q, 33_333, 700, 12, 5, 10);
        a.sample().mark(MARKER);
        check(p.callbackSubject(33_333_000L, 11) == null);
        check(p.callbackSubject(700, 11) == null);
        check(!p.rendered(other, 12, 11));
        check(!p.rendered(a, 14, 11));
        check(p.rendered(a, 12, 11));
        check(!p.rendered(a, 12, 12));
    }

    private static void sameTagMustBracketTheReadback() {
        var p = new OfflineSurfaceProbe();
        var a = release(p, 0, 700, 12, 5, 10);
        check(!a.sample().brackets(0, 700));
        check(!a.sample().brackets(700, 800));
        check(!a.sample().brackets(800, 800));
        check(a.sample().brackets(700, 700));
    }

    private static void unchangedAbsoluteReceiptBudget() {
        var p = new OfflineSurfaceProbe();
        var a = release(p, 0, 700, 12, 0, 200);
        a.sample().mark(MARKER);
        var b = release(p, 33_333, 800, 14, 801, 802);
        check(a.sample().untilMs() == 900 && b.sample().untilMs() == 900);
        check(p.rendered(a, 12, 899));
        b.sample().mark(MARKER);
        check(p.authorizes(b.sample(), 12, 14, 899));
        check(!p.authorizes(b.sample(), 12, 14, 900));
        check(p.expired(900) && p.callbackSubject(0, 900) == null);
    }

    private static void refusesReplayAndAThirdRelease() {
        var p = new OfflineSurfaceProbe();
        var a = release(p, 0, 700, 12, 5, 10);
        a.sample().mark(MARKER);
        p.observeSubmission(33_333, 19);
        var proposal = required(p.propose(33_333, 800, 20, 1000));
        check(p.released(proposal, 14, 20));
        check(!p.released(proposal, 15, 21));
        p.observeSubmission(66_667, 25);
        check(p.propose(66_667, 900, 26, 1000) == null);
        check(p.usedSuccessor());
    }

    private static OfflineSurfaceProbe.Released release(OfflineSurfaceProbe p, long pts, long tag,
                                                        long ticket, long submitted, long now) {
        p.observeSubmission(pts, submitted);
        var proposal = required(p.propose(pts, tag, now, 2_000));
        check(p.released(proposal, ticket, now));
        return required(p.snapshot(now)).current();
    }

    private static <T> T required(T value) {
        check(value != null);
        return value;
    }

    private static void check(boolean ok) {
        if (!ok) throw new AssertionError();
    }
}
