// SPDX-License-Identifier: GPL-3.0-or-later
package io.github.externalvnc.hpbridge;

/**
 * Review-only model of a two-stage proof. Never part of the app, and no
 * operation here produces a real codec callback, readback or native ticket.
 * Each input purporting to be a release/receipt has to originate from its
 * real platform boundary in a future adapter.
 */
final class OfflineTwoStageProofModel {
    // Reference identity deliberately disallows equal IDs from another scope.
    record Scope(long session, long codec, int generation) { }
    record NativeRelease() { }
    record Frame(Scope scope, long ordinal, long ptsUs, long tagNs, int marker, NativeRelease ticket) { }

    private static final class Facts {
        final Frame frame;
        boolean consumed;
        boolean callback;

        Facts(Frame frame) { this.frame = frame; }
    }

    private final Scope scope;
    private final long deadlineMs;
    private Facts first, successor;
    private boolean terminal;
    private boolean committed;

    OfflineTwoStageProofModel(Scope scope, long deadlineMs) {
        this.scope = scope;
        this.deadlineMs = deadlineMs;
    }

    boolean mayReleaseSuccessor(Scope live, long nowMs) {
        return active(live, nowMs) && first != null && first.consumed && !first.callback && successor == null;
    }

    boolean onReleased(Frame frame, Scope live, long nowMs) {
        if (!active(live, nowMs) || frame == null || frame.scope != scope) return false;
        if (frame.ticket == null || frame.ordinal <= 0 || frame.ptsUs < 0 ||
                frame.tagNs <= 0 || frame.marker < 1 || frame.marker > 15 ||
                (frame.marker & 8) != (scope.generation == 2 ? 8 : 0)) {
            // An actual release we cannot safely remember changed the Surface.
            terminal = true;
            return false;
        }
        if (first == null) {
            first = new Facts(frame);
            return true;
        }
        if (!mayReleaseSuccessor(live, nowMs) || frame.ordinal - 1 != first.frame.ordinal ||
                frame.ptsUs <= first.frame.ptsUs || frame.tagNs <= first.frame.tagNs ||
                frame.ticket == first.frame.ticket) {
            // No ring overwrite on overflow, duplicate release or side-effect
            // outside the two-step contract. The entire reveal stays closed.
            terminal = true;
            return false;
        }
        successor = new Facts(frame);
        return true;
    }

    boolean onConsumed(Scope live, long ordinal, NativeRelease nativeTicket, long beforeNs,
                       long afterNs, int marker, long nowMs) {
        if (!active(live, nowMs)) return false;
        Facts f = latest();
        if (f == null || f != find(ordinal, nativeTicket) || beforeNs != f.frame.tagNs ||
                afterNs != f.frame.tagNs || marker != f.frame.marker) return false;
        f.consumed = true;
        return true;
    }

    boolean onRealCodecReceipt(Scope live, long ordinal, NativeRelease nativeTicket,
                               long callbackPtsUs, long nowMs) {
        if (!active(live, nowMs)) return false;
        Facts f = find(ordinal, nativeTicket);
        if (f == null || f.frame.ptsUs != callbackPtsUs || f.callback) return false;
        f.callback = true;
        return true;
    }

    boolean tryCommit(Scope live, long ordinal, NativeRelease nativeTicket, long liveTagNs, long nowMs) {
        if (!active(live, nowMs) || first == null || !first.callback || !first.consumed) return false;
        Facts f = latest();
        if (f != find(ordinal, nativeTicket) || !f.consumed || liveTagNs != f.frame.tagNs) return false;
        committed = true;
        return true;
    }

    void retire() { terminal = true; }

    private boolean active(Scope live, long nowMs) {
        return scope.generation >= 1 && scope.generation <= 2 && live == scope &&
                nowMs >= 0 && nowMs < deadlineMs && !terminal && !committed;
    }

    private Facts latest() { return successor == null ? first : successor; }

    private Facts find(long ordinal, NativeRelease ticket) {
        if (matches(first, ordinal, ticket)) return first;
        return matches(successor, ordinal, ticket) ? successor : null;
    }

    private static boolean matches(Facts f, long ordinal, NativeRelease ticket) {
        return f != null && f.frame.ordinal == ordinal && f.frame.ticket == ticket;
    }
}
