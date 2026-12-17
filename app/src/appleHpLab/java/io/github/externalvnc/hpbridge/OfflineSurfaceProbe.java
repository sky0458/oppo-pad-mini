// SPDX-License-Identifier: GPL-3.0-or-later
package io.github.externalvnc.hpbridge;

import java.util.concurrent.atomic.AtomicInteger;

/** Offline validation only. One worker reserves; Main can only observe the exact live sample. */
final class OfflineSurfaceProbe {
    // Start before the accepted native submit. Rust still checks its
    // original 1 second submitted receipt window; this does not extend it.
    private static final long MAX_PAIR_MS = 900;
    private static final long FIXTURE_CODEC_ORIGIN_US = 1_000_000L;

    static long codecTicketForFixture(long mediaPtsUs) {
        return mediaPtsUs >= 0 && mediaPtsUs <= Long.MAX_VALUE - FIXTURE_CODEC_ORIGIN_US
                ? mediaPtsUs + FIXTURE_CODEC_ORIGIN_US : -1;
    }
    static final int OWN_MARKER = 64;

    static final int RELEASE_KICK = 1;
    static final int VIEW_UPDATE = 2;
    static final int MAIN_RECEIPT = 4;
    static final int READBACK = 8;
    static final int NO_BITMAP = 16;
    static final int TAG_ZERO = 32;
    static final int TAG_OLDER = 64;
    static final int TAG_EXACT = 128;
    static final int TAG_NEWER = 256;
    static final int TAG_ADVANCED_DURING_COPY = 512;
    static final int MARKER_MISMATCH = 1024;
    static final int PROBE_EXPIRED = 2048;
    static final int CALLBACK_FOR_OTHER_SAMPLE = 4096;
    static final int RUST_RECEIPT_REJECTED = 8192;
    static final int SUCCESSOR_RELEASED = 16384;

    record Sample(long mediaPtsUs, long codecPtsUs, long surfaceNs, long untilMs, AtomicInteger frameEvidence) {
        Sample(long ptsUs, long surfaceNs, long untilMs, AtomicInteger frameEvidence) {
            this(ptsUs, ptsUs, surfaceNs, untilMs, frameEvidence);
        }

        void mark(int flag) { set(frameEvidence, flag); }
        int bits() { return frameEvidence.get(); }

        boolean brackets(long before, long after) {
            return before == surfaceNs && after == surfaceNs;
        }
    }

    record Released(Sample sample, long nativeTicket) { }
    record Pair(Released first, Released current, long firstReceipt) { }
    record Proposal(OfflineSurfaceProbe owner, Pair prior, Sample sample, long consumedFirst) { }

    private final AtomicInteger progress = new AtomicInteger();
    private final OfflineCallbackLedger callbacks = new OfflineCallbackLedger();
    private final OfflineListenerAudit listener;
    // Only the codec worker writes this, after an actual successful
    // native platform boundary. Main only reads it and samples the view.
    private volatile Pair pair;

    OfflineSurfaceProbe() { this(new OfflineListenerAudit.Attempt()); }

    OfflineSurfaceProbe(OfflineListenerAudit.Attempt attempt) {
        listener = new OfflineListenerAudit(attempt);
    }

    OfflineListenerAudit listener() { return listener; }

    void listenerPulseRan(int phase, boolean current, long nowMs, long generationUntilMs) {
        boolean within = nowMs < generationUntilMs
                && (phase == OfflineListenerAudit.LISTENER || snapshot(nowMs) != null);
        listener.ran(phase, current, within);
    }

    void observeListenerEntry(long codecPts, long nowMs, int gates) {
        // The expired pair is readable for attribution, never for an actual receipt.
        Pair p = pair;
        OfflineListenerAudit.Pts relation = OfflineListenerAudit.Pts.UNRELEASED;
        if (p != null) {
            if (p.first.sample.codecPtsUs == codecPts) relation = OfflineListenerAudit.Pts.A;
            else if (p.current != p.first && p.current.sample.codecPtsUs == codecPts)
                relation = OfflineListenerAudit.Pts.B;
            else relation = OfflineListenerAudit.Pts.OTHER;
        }
        listener.entry(gates, relation, p != null && nowMs >= p.current.sample.untilMs);
    }

    Pair snapshot(long nowMs) {
        Pair p = pair;
        return p != null && nowMs < p.current.sample.untilMs ? p : null;
    }

    Sample active(long nowMs) {
        Pair p = snapshot(nowMs);
        return p == null ? null : p.current.sample;
    }

    boolean owns(Sample sample, long nowMs) { return sample != null && sample == active(nowMs); }

    boolean expired(long nowMs) { return pair != null && snapshot(nowMs) == null; }

    boolean usedSuccessor() {
        Pair p = pair;
        return p != null && p.current != p.first;
    }

    private static boolean consumed(Released r) { return (r.sample.bits() & OWN_MARKER) != 0; }

    boolean canTakeOutput(long nowMs) {
        Pair p = pair;
        return p == null || (p.first == p.current && p.firstReceipt == 0 &&
                nowMs < p.first.sample.untilMs && consumed(p.first));
    }

    Proposal propose(long codecPtsUs, long surfaceNs, long nowMs, long generationUntilMs) {
        if (!canTakeOutput(nowMs) || codecPtsUs < 0 || surfaceNs <= 0) return null;
        Pair prior = pair;
        // Look up the exact stamp accepted at input, never invert an arbitrary output PTS.
        var accepted = callbacks.submission(codecPtsUs);
        if (accepted == null) return null;
        long submitted = accepted.beforeMs();
        long mediaPtsUs = accepted.mediaPtsUs();
        if (submitted < 0 || submitted > nowMs || nowMs - submitted >= MAX_PAIR_MS) return null;
        long until = Math.min(generationUntilMs, submitted + MAX_PAIR_MS);
        if (prior != null) {
            if (mediaPtsUs <= prior.first.sample.mediaPtsUs || codecPtsUs <= prior.first.sample.codecPtsUs
                    || surfaceNs <= prior.first.sample.surfaceNs) return null;
            until = Math.min(until, prior.first.sample.untilMs);
        }
        if (nowMs >= until) return null;
        Sample sample = new Sample(mediaPtsUs, codecPtsUs, surfaceNs, until, new AtomicInteger());
        return new Proposal(this, prior, sample, prior == null ? 0 : prior.first.nativeTicket);
    }

    boolean released(Proposal proposal, long rustTicket, long nowMs) {
        // This does not invent a release: the caller must already have
        // completed the real Rust-guarded MediaCodec releaseOutputBuffer.
        Pair prior = pair;
        if (proposal.owner != this || rustTicket <= 0 || prior != proposal.prior ||
                (prior != null && (rustTicket <= prior.first.nativeTicket || prior.firstReceipt != 0))) return false;
        Released newFrame = new Released(proposal.sample, rustTicket);
        callbacks.recordRelease(proposal.sample, nowMs);
        pair = prior == null ? new Pair(newFrame, newFrame, 0) : new Pair(prior.first, newFrame, 0);
        if (prior != null) mark(SUCCESSOR_RELEASED);
        else listener.firstReleased(proposal.sample.mediaPtsUs() == 0, proposal.sample.codecPtsUs() == 0);
        return true;
    }

    Released callbackSubject(long codecPtsUs, long nowMs) {
        Pair p = snapshot(nowMs);
        return p == null || p.firstReceipt != 0 || p.first.sample.codecPtsUs != codecPtsUs ? null : p.first;
    }

    boolean rendered(Released first, long actualReceipt, long nowMs) {
        Pair p = snapshot(nowMs);
        if (p == null || p.first != first || p.firstReceipt != 0 || first.nativeTicket != actualReceipt) return false;
        pair = new Pair(first, p.current, actualReceipt);
        return true;
    }

    boolean authorizes(Sample visible, long firstReceipt, long visibleTicket, long nowMs) {
        Pair p = snapshot(nowMs);
        return p != null && p.firstReceipt > 0 && p.firstReceipt == firstReceipt &&
                p.current.nativeTicket == visibleTicket && p.current.sample == visible &&
                consumed(p.first) && consumed(p.current);
    }

    void observeSubmission(long ptsUs, long beforeMs) { callbacks.recordSubmission(ptsUs, beforeMs); }

    void observeSubmission(long mediaPtsUs, long codecPtsUs, long beforeMs) {
        callbacks.recordSubmission(mediaPtsUs, codecPtsUs, beforeMs);
    }

    void observeCallback(Sample active, long ptsUs, long renderedNs, long nowMs, long nowNs, int consumedBit) {
        callbacks.recordCallback(active, ptsUs, renderedNs, nowMs, nowNs, consumedBit);
    }

    String callbackSummary() { return callbacks.summary(); }

    int lastFrameBits() {
        Pair p = pair;
        return p == null ? 0 : p.current.sample.bits();
    }

    int firstFrameBits() {
        Pair p = pair;
        return p == null ? 0 : p.first.sample.bits();
    }

    void observe(long ns, Sample sample) {
        mark(ns == sample.surfaceNs ? TAG_EXACT : ns == 0 ? TAG_ZERO :
                ns < sample.surfaceNs ? TAG_OLDER : TAG_NEWER);
    }

    private static void set(AtomicInteger bits, int flag) {
        if ((bits.get() & flag) == 0) bits.getAndAccumulate(flag, (old, add) -> old | add);
    }

    void mark(int flag) { set(progress, flag); }

    int bits() { return progress.get(); }
}
