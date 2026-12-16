// SPDX-License-Identifier: GPL-3.0-or-later
package io.github.externalvnc.hpbridge;

/** Tests the helper used by the offline Android player, not MediaCodec or HP. */
final class OfflineSurfaceProbeTest {
    public static void main(String[] args) {
        requiresPositiveDistinctTagHeldUntilDeadline();
        rejectsStaleScopeAndSampleAfterExpiry();
        requiresSameActualTagBeforeAndAfterReadback();
        failedPlatformReleaseDoesNotLeaveAClaim();
        cutOffAtGenerationDeadline();
        reportsBoundedProgressCategories();
        keepsEachFramesEvidenceSeparate();
        System.out.println("Offline Surface probe: 7 host regression cases passed; no Android hardware exercised");
    }

    private static void requiresPositiveDistinctTagHeldUntilDeadline() {
        var gate = new OfflineSurfaceProbe();
        check(gate.reserve(0, 0, 10, 1000) == null);
        check(gate.reserve(0, -1, 10, 1000) == null);
        var valid = required(gate.reserve(0, 17, 10, 1000));
        check(valid.mediaPtsUs() == 0);
        check(valid.surfaceNs() == 17);
        check(gate.reserve(33_333L, 18, 249, 1000) == null);
        check(gate.reserve(33_333L, 17, 250, 1000) == null);
        check(gate.reserve(33_333L, 16, 250, 1000) == null);
        check(gate.reserve(33_333L, 18, 250, 1000) != null);
    }

    private static void rejectsStaleScopeAndSampleAfterExpiry() {
        var a = new OfflineSurfaceProbe();
        var b = new OfflineSurfaceProbe();
        var old = required(a.reserve(12, 42, 10, 900));
        var unrelated = required(b.reserve(12, 42, 10, 900));
        check(a.owns(old, 249) && b.owns(unrelated, 249));
        check(!a.owns(unrelated, 249) && !b.owns(old, 249));
        check(!a.owns(old, 250) && a.active(250) == null);
        var next = required(a.reserve(13, 43, 250, 900));
        check(!a.owns(old, 250) && a.owns(next, 250));
        a.abandon(old);
        check(a.owns(next, 250));
    }

    private static void requiresSameActualTagBeforeAndAfterReadback() {
        var a = new OfflineSurfaceProbe();
        var sample = required(a.reserve(0, 77, 10, 900));
        check(!sample.brackets(0, 0));
        check(!sample.brackets(0, 77));
        check(!sample.brackets(76, 77));
        check(!sample.brackets(77, 78));
        check(!sample.brackets(78, 78));
        check(sample.brackets(77, 77));
    }

    private static void failedPlatformReleaseDoesNotLeaveAClaim() {
        var a = new OfflineSurfaceProbe();
        var rejected = required(a.reserve(10, 77, 10, 900));
        a.abandon(rejected);
        check(!a.owns(rejected, 10) && a.active(10) == null);
        check(a.reserve(10, 77, 11, 900) == null);
        check(a.reserve(11, 78, 11, 900) != null);
    }

    private static void cutOffAtGenerationDeadline() {
        var a = new OfflineSurfaceProbe();
        var sample = required(a.reserve(100, 1000, 59, 60));
        check(sample.untilMs() == 60);
        check(a.owns(sample, 59));
        check(!a.owns(sample, 60) && a.reserve(101, 1001, 60, 60) == null);
    }

    private static void reportsBoundedProgressCategories() {
        var a = new OfflineSurfaceProbe();
        var sample = required(a.reserve(100, 1000, 10, 900));
        a.observe(0, sample);
        a.observe(10, sample);
        a.observe(1000, sample);
        a.observe(1001, sample);
        a.observe(1002, sample);
        a.mark(OfflineSurfaceProbe.MARKER_MISMATCH);
        a.mark(OfflineSurfaceProbe.MARKER_MISMATCH);
        var next = required(a.reserve(101, 2000, 250, 900));
        check(a.owns(next, 250));
        check(a.bits() == (OfflineSurfaceProbe.TAG_ZERO | OfflineSurfaceProbe.TAG_OLDER |
                OfflineSurfaceProbe.TAG_EXACT | OfflineSurfaceProbe.TAG_NEWER |
                OfflineSurfaceProbe.MARKER_MISMATCH | OfflineSurfaceProbe.PROBE_EXPIRED));
    }

    private static void keepsEachFramesEvidenceSeparate() {
        var a = new OfflineSurfaceProbe();
        var first = required(a.reserve(0, 1000, 10, 900));
        first.mark(4); // Release.
        first.mark(8); // Codec callback.
        a.released(first, 10);
        check(first.bits() == 12 && a.lastFrameBits() == 12);
        var second = required(a.reserve(33_333, 1001, 250, 900));
        check(a.lastFrameBits() == 12 && second.bits() == 0);
        second.mark(4 | 16 | 32 | 64); // Real release, timestamp, readback and marker, not callback.
        a.released(second, 250);
        check(first.bits() == 12 && a.lastFrameBits() == 116);
    }

    private static <T> T required(T value) {
        check(value != null);
        return value;
    }

    private static void check(boolean ok) {
        if (!ok) throw new AssertionError();
    }
}
