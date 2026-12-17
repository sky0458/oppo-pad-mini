// SPDX-License-Identifier: GPL-3.0-or-later
package io.github.externalvnc.hpbridge;

/**
 * Fixed-budget diagnostics for the known, synthetic offline GOP only. Owned
 * by the codec worker. A classification never grants a Rust receipt or reveal.
 */
final class OfflineCallbackLedger {
    private static final int CAP = 12; // The local fixture has twelve samples per independently decoded GOP.
    private static final int STOP_COUNT = 255;
    private static final long AGE_BUCKET_MS = 240;
    private static final long WITH_HEADROOM_MS = 900; // observe before the existing 1 s Rust receipt window
    private static final long LATE_NS = 50_000_000L;

    private record Released(OfflineSurfaceProbe.Sample sample, long releasedMs, long beforeSubmitMs) { }
    private final Released[] releases = new Released[CAP];
    record Submission(long mediaPtsUs, long codecPtsUs, long beforeMs) { }
    private final long[] submittedMediaPts = new long[CAP];
    private final long[] submittedCodecPts = new long[CAP];
    private final long[] beforeSubmitMs = new long[CAP];
    private int length, submittedLength;
    private int currentExact, expiredLatestExact, previousExact, consumedOneAfter, consumedManyAfter;
    private int distinctOlder, distinctOlderNonZero, expiredConsumedNonZero900;
    private int consumedOneNonZero900, consumedManyNonZero900;
    private int previousAge240, nsLike, tagLike, unknown, overflow, submitOverflow, handlerLate, invalidClock;

    void recordSubmission(long ptsUs, long beforeMs) {
        recordSubmission(ptsUs, ptsUs, beforeMs);
    }

    void recordSubmission(long mediaPtsUs, long codecPtsUs, long beforeMs) {
        if (submittedLength == CAP) {
            submitOverflow = add(submitOverflow);
            return;
        }
        submittedMediaPts[submittedLength] = mediaPtsUs;
        submittedCodecPts[submittedLength] = codecPtsUs;
        beforeSubmitMs[submittedLength++] = beforeMs;
    }

    private int submittedIndex(long codecPtsUs) {
        for (int i = submittedLength - 1; i >= 0; i--) {
            if (submittedCodecPts[i] == codecPtsUs) return i;
        }
        return -1;
    }

    Submission submission(long codecPtsUs) {
        int i = submittedIndex(codecPtsUs);
        return i < 0 ? null : new Submission(submittedMediaPts[i], submittedCodecPts[i], beforeSubmitMs[i]);
    }

    long beforeSubmission(long codecPtsUs) {
        int i = submittedIndex(codecPtsUs);
        return i < 0 ? -1L : beforeSubmitMs[i];
    }

    void recordRelease(OfflineSurfaceProbe.Sample sample, long releasedMs) {
        if (length == CAP) {
            overflow = add(overflow);
            return;
        }
        releases[length++] = new Released(sample, releasedMs, beforeSubmission(sample.codecPtsUs()));
    }

    void recordCallback(OfflineSurfaceProbe.Sample active, long ptsUs, long renderedNs,
                        long observedMs, long observedNs, int consumedBit) {
        // System time is an optional scheduling observation only, never
        // the identity of the frame or a replacement for its media PTS.
        if (renderedNs <= 0 || observedNs < renderedNs) invalidClock = add(invalidClock);
        else if (observedNs - renderedNs >= LATE_NS) handlerLate = add(handlerLate);

        for (int i = length - 1; i >= 0; i--) {
            Released entry = releases[i];
            OfflineSurfaceProbe.Sample sample = entry.sample;
            if (ptsUs != sample.codecPtsUs()) continue;
            boolean consumed = (sample.bits() & consumedBit) != 0;
            // Pre-JNI submit time is a conservative lower timestamp
            // bound, not a grant from the native receipt ledger.
            boolean timelyNonZero = sample.mediaPtsUs() != 0 && submitOverflow == 0 && entry.beforeSubmitMs >= 0 &&
                    observedMs >= entry.beforeSubmitMs &&
                    observedMs - entry.beforeSubmitMs <= WITH_HEADROOM_MS;
            if (sample == active) {
                currentExact = add(currentExact);
            } else if (i == length - 1 && overflow == 0) {
                expiredLatestExact = add(expiredLatestExact);
                if (consumed && timelyNonZero) expiredConsumedNonZero900 |= 1 << i;
            } else {
                previousExact = add(previousExact);
                distinctOlder |= 1 << i;
                if (sample.mediaPtsUs() != 0) distinctOlderNonZero |= 1 << i;
                if (observedMs >= entry.releasedMs && observedMs - entry.releasedMs >= AGE_BUCKET_MS) {
                    previousAge240 = add(previousAge240);
                }
                if (consumed && overflow == 0) {
                    if (length - 1 - i == 1) {
                        consumedOneAfter = add(consumedOneAfter);
                        if (timelyNonZero) consumedOneNonZero900 |= 1 << i;
                    } else {
                        consumedManyAfter = add(consumedManyAfter);
                        if (timelyNonZero) consumedManyNonZero900 |= 1 << i;
                    }
                }
            }
            return;
        }

        // Unit/tag lookalikes are diagnostic hypotheses only, never converted
        // or forwarded to Rust. Exact submitted codec PTS wins above.
        boolean nsMatch = false;
        boolean tagMatch = false;
        if (ptsUs > 0) {
            for (int i = 0; i < length; i++) {
                OfflineSurfaceProbe.Sample sample = releases[i].sample;
                nsMatch |= ptsUs % 1_000L == 0 && ptsUs / 1_000L == sample.codecPtsUs();
                tagMatch |= ptsUs == sample.surfaceNs() || ptsUs == sample.surfaceNs() / 1_000L;
            }
        }
        if (nsMatch) nsLike = add(nsLike);
        if (tagMatch) tagLike = add(tagLike);
        if (!nsMatch && !tagMatch) unknown = add(unknown);
    }

    String summary() {
        return "cbCur=" + currentExact + " cbExp=" + expiredLatestExact
                + " cbExpConsumedNz900=" + Integer.bitCount(expiredConsumedNonZero900) + " cbOld=" + previousExact
                + " cbOldConsumed1=" + consumedOneAfter + " cbOldConsumed2p=" + consumedManyAfter
                + " cbOldAge240=" + previousAge240 + " cbOldDistinct=" + Integer.bitCount(distinctOlder)
                + " cbOldDistinctNonZero=" + Integer.bitCount(distinctOlderNonZero)
                + " cbOldConsumed1Nz900=" + Integer.bitCount(consumedOneNonZero900)
                + " cbOldConsumed2pNz900=" + Integer.bitCount(consumedManyNonZero900)
                + " cbNsLike=" + nsLike + " cbTagLike=" + tagLike
                + " cbUnknown=" + unknown + " cbOverflow=" + overflow + " cbSubmitOverflow=" + submitOverflow
                + " cbHandlerLate50=" + handlerLate + " cbSysClockInvalid=" + invalidClock;
    }

    private static int add(int count) { return count == STOP_COUNT ? count : count + 1; }
}
