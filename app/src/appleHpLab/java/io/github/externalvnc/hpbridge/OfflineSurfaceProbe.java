// SPDX-License-Identifier: GPL-3.0-or-later
package io.github.externalvnc.hpbridge;

import java.util.concurrent.atomic.AtomicInteger;

/** Offline validation only. One worker reserves; Main can only observe the exact live sample. */
final class OfflineSurfaceProbe {
    private static final long HOLD_MS = 240;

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

    record Sample(long mediaPtsUs, long surfaceNs, long untilMs, AtomicInteger frameEvidence) {
        void mark(int flag) { set(frameEvidence, flag); }
        int bits() { return frameEvidence.get(); }

        boolean brackets(long before, long after) {
            return before == surfaceNs && after == surfaceNs;
        }
    }

    private final AtomicInteger progress = new AtomicInteger();
    private final OfflineCallbackLedger callbacks = new OfflineCallbackLedger();
    private volatile Sample pending;
    private Sample lastReleased; // read/written only on the codec worker, for the one terminal log record
    private long lastSurfaceNs; // worker only

    Sample active(long nowMs) {
        Sample sample = pending;
        return sample != null && nowMs < sample.untilMs ? sample : null;
    }

    boolean owns(Sample sample, long nowMs) {
        return sample != null && sample == active(nowMs);
    }

    Sample reserve(long mediaPtsUs, long surfaceNs, long nowMs, long generationUntilMs) {
        if (active(nowMs) != null || mediaPtsUs < 0 || surfaceNs <= lastSurfaceNs ||
                nowMs >= generationUntilMs) return null;
        if (pending != null) mark(PROBE_EXPIRED);
        Sample sample = new Sample(mediaPtsUs, surfaceNs, Math.min(generationUntilMs, nowMs + HOLD_MS),
                new AtomicInteger());
        lastSurfaceNs = surfaceNs;
        pending = sample;
        return sample;
    }

    void abandon(Sample sample) {
        if (pending == sample) pending = null;
    }

    void observeSubmission(long ptsUs, long beforeMs) { callbacks.recordSubmission(ptsUs, beforeMs); }

    void released(Sample sample, long nowMs) {
        lastReleased = sample;
        callbacks.recordRelease(sample, nowMs);
    }

    void observeCallback(Sample active, long ptsUs, long renderedNs, long nowMs, long nowNs, int consumedBit) {
        callbacks.recordCallback(active, ptsUs, renderedNs, nowMs, nowNs, consumedBit);
    }

    String callbackSummary() { return callbacks.summary(); }

    int lastFrameBits() { return lastReleased == null ? 0 : lastReleased.bits(); }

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
