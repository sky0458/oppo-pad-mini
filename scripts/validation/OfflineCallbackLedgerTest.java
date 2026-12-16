// SPDX-License-Identifier: GPL-3.0-or-later
package io.github.externalvnc.hpbridge;

final class OfflineCallbackLedgerTest {
    private static final int MARKER = 64;
    private static final long NOW = 9_000_000_000L;

    public static void main(String[] args) {
        distinguishesReuseFromCurrentAndExpired();
        classifiesPlausibleUnitAndTagMixupsWithoutMerging();
        doesNotRotateAwayKnownSamplesOnOverflow();
        requiresOneSameFrameForEveryCriterion();
        System.out.println("Offline callback audit: 4 host cases passed; no Android events simulated as acceptance");
    }

    private static void distinguishesReuseFromCurrentAndExpired() {
        var ledger = new OfflineCallbackLedger();
        var probe = new OfflineSurfaceProbe();
        var a = open(ledger, probe, 0, 5_000_000_000L, 10);
        a.mark(MARKER);
        ledger.recordCallback(a, 0, NOW, 50, NOW, MARKER);
        ledger.recordCallback(null, 0, NOW, 250, NOW, MARKER);
        var b = open(ledger, probe, 33_333, 5_100_000_000L, 251);
        ledger.recordCallback(b, 0, NOW - 51_000_000L, 256, NOW, MARKER);
        var c = open(ledger, probe, 66_667, 5_500_000_000L, 491);
        ledger.recordCallback(c, 0, NOW, 492, NOW, MARKER);
        ledger.recordCallback(c, b.mediaPtsUs(), NOW, 495, NOW, MARKER);
        expect(ledger, "cbCur=1", "cbExp=1", "cbOld=3", "cbOldConsumed1=1",
                "cbOldConsumed2p=1", "cbOldAge240=3", "cbOldDistinct=2", "cbOldDistinctNonZero=1", "cbHandlerLate50=1");
    }

    private static void classifiesPlausibleUnitAndTagMixupsWithoutMerging() {
        var ledger = new OfflineCallbackLedger();
        var probe = new OfflineSurfaceProbe();
        var a = open(ledger, probe, 33_333, 7_823_651_992L, 10);
        ledger.recordCallback(a, a.mediaPtsUs() * 1_000L, NOW, 20, NOW, MARKER);
        ledger.recordCallback(a, a.surfaceNs(), NOW, 21, NOW, MARKER);
        ledger.recordCallback(a, a.surfaceNs() / 1_000L, NOW, 22, NOW, MARKER);
        ledger.recordCallback(a, -1, 0, 23, NOW, MARKER);
        expect(ledger, "cbCur=0", "cbExp=0", "cbOld=0", "cbNsLike=1", "cbTagLike=2",
                "cbUnknown=1", "cbSysClockInvalid=1");
    }

    private static void doesNotRotateAwayKnownSamplesOnOverflow() {
        var ledger = new OfflineCallbackLedger();
        var probe = new OfflineSurfaceProbe();
        var first = open(ledger, probe, 0, 400_000_000L, 0);
        first.mark(MARKER);
        OfflineSurfaceProbe.Sample latest = first;
        for (int i = 1; i <= 12; i++) {
            latest = open(ledger, probe, i * 33_333, 400_000_000L + i, i * 240L);
        }
        ledger.recordCallback(latest, 0, NOW, 2_950, NOW, MARKER);
        ledger.recordCallback(latest, latest.mediaPtsUs(), NOW, 2_951, NOW, MARKER);
        for (int i = 0; i < 300; i++) {
            ledger.recordCallback(latest, -1, NOW, 2_952, NOW, MARKER);
        }
        expect(ledger, "cbCur=0", "cbOld=1", "cbOldConsumed1=0", "cbOldConsumed2p=0",
                "cbUnknown=255", "cbOverflow=1");
    }

    private static void requiresOneSameFrameForEveryCriterion() {
        var ledger = new OfflineCallbackLedger();
        var probe = new OfflineSurfaceProbe();

        // Zero from a correctly consumed sample plus a distinct nonzero
        // callback for different pixels is not joint evidence.
        ledger.recordSubmission(0, 0);
        var a = open(ledger, probe, 0, 8_500_000_000L, 10);
        a.mark(MARKER);
        ledger.recordSubmission(33_333, 230);
        var b = open(ledger, probe, 33_333, 8_600_000_000L, 250);
        ledger.recordCallback(b, a.mediaPtsUs(), NOW, 255, NOW, MARKER);
        ledger.recordSubmission(66_667, 480);
        var c = open(ledger, probe, 66_667, 8_700_000_000L, 490);
        ledger.recordCallback(c, b.mediaPtsUs(), NOW, 495, NOW, MARKER);
        c.mark(MARKER);
        ledger.recordCallback(probe.active(730), c.mediaPtsUs(), NOW, 730, NOW, MARKER);
        expect(ledger, "cbExpConsumedNz900=1");
        ledger.recordSubmission(100_000, 720);
        var d = open(ledger, probe, 100_000, 8_800_000_000L, 730);
        expect(ledger, "cbOldConsumed1Nz900=0", "cbOldConsumed2pNz900=0");

        // Callback is for c after precisely one later release, with original
        // nonzero PTS and both earlier facts attached to c, not b or d.
        ledger.recordCallback(d, c.mediaPtsUs(), NOW, 770, NOW, MARKER);
        ledger.recordCallback(d, c.mediaPtsUs(), NOW, 771, NOW, MARKER);
        d.mark(MARKER);
        var e = open(ledger, probe, 133_333, 8_900_000_000L, 970);
        var f = open(ledger, probe, 166_667, 9_000_000_000L, 1210);
        ledger.recordCallback(f, d.mediaPtsUs(), NOW, 1240, NOW, MARKER);
        e.mark(MARKER); // E was not tracked at submit time.
        ledger.recordCallback(f, e.mediaPtsUs(), NOW, 1241, NOW, MARKER);
        ledger.recordCallback(f, c.mediaPtsUs(), NOW, 1381, NOW, MARKER); // > 900 ms since c's pre-submit.
        expect(ledger, "cbOldConsumed1Nz900=1", "cbOldConsumed2pNz900=1");
    }

    private static OfflineSurfaceProbe.Sample open(OfflineCallbackLedger ledger, OfflineSurfaceProbe probe,
                                                   long pts, long tag, long now) {
        var frame = probe.reserve(pts, tag, now, 4_000);
        if (frame == null) throw new AssertionError("expected a local slot");
        ledger.recordRelease(frame, now);
        return frame;
    }

    private static void expect(OfflineCallbackLedger ledger, String... keys) {
        var actual = java.util.Set.of(ledger.summary().split(" "));
        for (String key : keys) if (!actual.contains(key)) throw new AssertionError(key + ": " + actual);
    }
}
