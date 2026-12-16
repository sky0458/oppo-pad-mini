// SPDX-License-Identifier: GPL-3.0-or-later
package io.github.externalvnc.hpbridge;

import io.github.externalvnc.hpbridge.OfflineTwoStageProofModel.*;

final class OfflineTwoStageProofModelTest {
    private static final Scope OWNER = new Scope(4, 8, 1);

    public static void main(String[] args) {
        oneFrameProvesItselfWithNoSuccessor();
        lateExactFirstRequiresIndependentCurrentSuccessor();
        unrelatedEpochOrTicketCannotAuthorize();
        wrongPtsIncludingUnitsAndTagCannotJoin();
        incorrectMarkerOrTagCannotJoin();
        secondCallbackDoesNotSpeakForFirst();
        deadlineAndRetireFailClosed();
        overflowOrUnpermittedSurfaceAdvanceCannotShow();
        secondGenerationMustProveItsOwnMarkerAndTicket();
        unsolicitedSuccessorAfterFirstHadBothFactsClosesGate();
        System.out.println("Offline two-stage proof: 10 host model cases passed; model only, not enabled on Android");
    }

    private static void oneFrameProvesItselfWithNoSuccessor() {
        var gate = new OfflineTwoStageProofModel(OWNER, 120);
        var a = frame(10, 0, 1000, 1);
        check(gate.onReleased(a, OWNER, 10));
        check(gate.onRealCodecReceipt(OWNER, a.ordinal(), a.ticket(), 0, 11));
        check(!commit(gate, a, 11));
        consume(gate, a, 20);
        check(!gate.mayReleaseSuccessor(OWNER, 20));
        check(commit(gate, a, 21));
        check(!commit(gate, a, 22));
    }

    private static void lateExactFirstRequiresIndependentCurrentSuccessor() {
        var gate = new OfflineTwoStageProofModel(OWNER, 200);
        var a = frame(10, 0, 1000, 1);
        var b = frame(11, 33_333, 2000, 2);
        check(gate.onReleased(a, OWNER, 10));
        check(!gate.mayReleaseSuccessor(OWNER, 11));
        consume(gate, a, 15);
        check(gate.mayReleaseSuccessor(OWNER, 20));
        check(gate.onReleased(b, OWNER, 21));
        check(gate.onRealCodecReceipt(OWNER, a.ordinal(), a.ticket(), a.ptsUs(), 22));
        check(!commit(gate, a, 23));
        check(!commit(gate, b, 24));
        check(!gate.onConsumed(OWNER, b.ordinal(), b.ticket(), b.tagNs(), b.tagNs(), a.marker(), 24));
        check(!gate.onConsumed(OWNER, a.ordinal(), a.ticket(), a.tagNs(), a.tagNs(), a.marker(), 24));
        check(!commit(gate, b, 24));
        consume(gate, b, 25);
        check(!gate.tryCommit(OWNER, b.ordinal(), b.ticket(), a.tagNs(), 26));
        check(commit(gate, b, 27));
    }

    private static void unrelatedEpochOrTicketCannotAuthorize() {
        var g = new OfflineTwoStageProofModel(OWNER, 300);
        var a = frame(1, 0, 980, 3);
        check(g.onReleased(a, OWNER, 10));
        consume(g, a, 11);
        var sameNumbers = new Scope(4, 8, 1);
        var newGeneration = new Scope(4, 9, 2);
        check(!g.onRealCodecReceipt(sameNumbers, a.ordinal(), a.ticket(), a.ptsUs(), 12));
        check(!g.onRealCodecReceipt(newGeneration, a.ordinal(), a.ticket(), a.ptsUs(), 12));
        check(!g.onRealCodecReceipt(OWNER, a.ordinal(), new NativeRelease(), a.ptsUs(), 12));
        check(!g.onRealCodecReceipt(OWNER, a.ordinal() + 1, a.ticket(), a.ptsUs(), 12));
        check(!commit(g, a, 13));
    }

    private static void wrongPtsIncludingUnitsAndTagCannotJoin() {
        var g = new OfflineTwoStageProofModel(OWNER, 300);
        var a = frame(1, 33_333, 70_001_000_000L, 3);
        check(g.onReleased(a, OWNER, 10));
        consume(g, a, 11);
        check(!g.onRealCodecReceipt(OWNER, a.ordinal(), a.ticket(), a.ptsUs() * 1_000L, 12));
        check(!g.onRealCodecReceipt(OWNER, a.ordinal(), a.ticket(), a.ptsUs() + 1, 12));
        check(!g.onRealCodecReceipt(OWNER, a.ordinal(), a.ticket(), a.tagNs(), 12));
        check(!commit(g, a, 13));
    }

    private static void incorrectMarkerOrTagCannotJoin() {
        var g = new OfflineTwoStageProofModel(OWNER, 300);
        var a = frame(1, 0, 1_000, 4);
        check(g.onReleased(a, OWNER, 10));
        check(g.onRealCodecReceipt(OWNER, a.ordinal(), a.ticket(), a.ptsUs(), 12));
        check(!g.onConsumed(OWNER, a.ordinal(), a.ticket(), a.tagNs() - 1, a.tagNs(), a.marker(), 13));
        check(!g.onConsumed(OWNER, a.ordinal(), a.ticket(), a.tagNs(), a.tagNs() + 1, a.marker(), 13));
        check(!g.onConsumed(OWNER, a.ordinal(), a.ticket(), a.tagNs(), a.tagNs(), a.marker() | 8, 13));
        check(!commit(g, a, 14));
    }

    private static void secondCallbackDoesNotSpeakForFirst() {
        var g = new OfflineTwoStageProofModel(OWNER, 300);
        var a = frame(1, 0, 1_000, 4);
        var b = frame(2, 33_333, 2_000, 5);
        check(g.onReleased(a, OWNER, 10));
        consume(g, a, 11);
        check(g.onReleased(b, OWNER, 21));
        consume(g, b, 22);
        check(g.onRealCodecReceipt(OWNER, b.ordinal(), b.ticket(), b.ptsUs(), 23));
        check(!g.onRealCodecReceipt(OWNER, a.ordinal(), a.ticket(), b.ptsUs(), 23));
        check(!commit(g, b, 24));
    }

    private static void deadlineAndRetireFailClosed() {
        var a = frame(1, 0, 1_000, 4);
        var g = new OfflineTwoStageProofModel(OWNER, 50);
        check(g.onReleased(a, OWNER, 10));
        consume(g, a, 11);
        check(!g.onRealCodecReceipt(OWNER, a.ordinal(), a.ticket(), a.ptsUs(), 50));
        check(!g.mayReleaseSuccessor(OWNER, 50));
        check(!commit(g, a, 50));
        var h = new OfflineTwoStageProofModel(OWNER, 50);
        check(h.onReleased(a, OWNER, 10));
        consume(h, a, 11);
        check(h.onRealCodecReceipt(OWNER, a.ordinal(), a.ticket(), a.ptsUs(), 12));
        h.retire();
        check(!commit(h, a, 13));
    }

    private static void overflowOrUnpermittedSurfaceAdvanceCannotShow() {
        var a = frame(1, 0, 1_000, 4);
        var b = frame(2, 33_333, 2_000, 5);
        var c = frame(3, 66_667, 3_000, 6);
        var g = new OfflineTwoStageProofModel(OWNER, 400);
        check(g.onReleased(a, OWNER, 10));
        check(!g.onReleased(b, OWNER, 11));
        check(!g.onConsumed(OWNER, a.ordinal(), a.ticket(), a.tagNs(), a.tagNs(), a.marker(), 12));
        check(!commit(g, a, 12));

        g = new OfflineTwoStageProofModel(OWNER, 400);
        check(g.onReleased(a, OWNER, 10));
        consume(g, a, 11);
        check(g.onReleased(b, OWNER, 20));
        consume(g, b, 21);
        check(g.onRealCodecReceipt(OWNER, a.ordinal(), a.ticket(), a.ptsUs(), 22));
        check(!g.onReleased(c, OWNER, 23));
        check(!commit(g, b, 24));
    }

    private static void secondGenerationMustProveItsOwnMarkerAndTicket() {
        var later = new Scope(4, 9, 2);
        var a = frame(1, 0, 1_000, 1);
        var next = new Frame(later, 1, 400_000, 2_000, 9, new NativeRelease());
        var g = new OfflineTwoStageProofModel(later, 400);
        check(!g.onReleased(a, later, 10));
        check(g.onReleased(next, later, 10));
        check(!g.onConsumed(later, next.ordinal(), next.ticket(), next.tagNs(), next.tagNs(), a.marker(), 11));
        check(!g.onRealCodecReceipt(later, a.ordinal(), a.ticket(), a.ptsUs(), 12));
        check(!g.tryCommit(later, next.ordinal(), next.ticket(), next.tagNs(), 13));
        check(g.onConsumed(later, next.ordinal(), next.ticket(), next.tagNs(), next.tagNs(), next.marker(), 14));
        check(g.onRealCodecReceipt(later, next.ordinal(), next.ticket(), next.ptsUs(), 15));
        check(g.tryCommit(later, next.ordinal(), next.ticket(), next.tagNs(), 16));
    }

    private static void unsolicitedSuccessorAfterFirstHadBothFactsClosesGate() {
        var model = new OfflineTwoStageProofModel(OWNER, 400);
        var a = frame(1, 0, 1_000, 4);
        var b = frame(2, 33_333, 2_000, 5);
        check(model.onReleased(a, OWNER, 10));
        consume(model, a, 11);
        check(model.onRealCodecReceipt(OWNER, a.ordinal(), a.ticket(), a.ptsUs(), 12));
        check(!model.mayReleaseSuccessor(OWNER, 13));
        check(!model.onReleased(b, OWNER, 14)); // A platform release happened outside the model's permission.
        check(!commit(model, a, 15));
        check(!commit(model, b, 15));
    }

    private static Frame frame(long ordinal, long pts, long tag, int marker) {
        return new Frame(OWNER, ordinal, pts, tag, marker, new NativeRelease());
    }

    private static void consume(OfflineTwoStageProofModel g, Frame f, long now) {
        check(g.onConsumed(OWNER, f.ordinal(), f.ticket(), f.tagNs(), f.tagNs(), f.marker(), now));
    }

    private static boolean commit(OfflineTwoStageProofModel g, Frame f, long now) {
        return g.tryCommit(OWNER, f.ordinal(), f.ticket(), f.tagNs(), now);
    }

    private static void check(boolean v) { if (!v) throw new AssertionError(); }
}
