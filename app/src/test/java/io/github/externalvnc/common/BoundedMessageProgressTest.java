package io.github.externalvnc.common;

import org.junit.Test;
import static org.junit.Assert.*;

public class BoundedMessageProgressTest {
    private static final long S = 1_000_000_000L;

    @Test public void activeRectangleProgressOverridesMisleadingRecentSocketRead() {
        var rect = new RectangleProgress();
        rect.start(6, 3840, 2160, 8_388_608L, S);
        rect.payloadConsumed(65_536, 10 * S);
        assertTrue(BoundedMessageProgress.allowsTransportExtension(11 * S, S, 10 * S, 10 * S, rect));
        rect.payloadConsumed(65_537, 25 * S);
        assertTrue(BoundedMessageProgress.allowsTransportExtension(25 * S, S, 25 * S, 25 * S, rect));
        assertFalse(BoundedMessageProgress.allowsTransportExtension(40 * S, S, 40 * S, 40 * S, rect));
        rect.end();
        rect.start(6, 3840, 2160, 8_388_608L, S);
        rect.payloadConsumed(1, 17 * S);
        assertFalse("recent micro-read must not extend response deadline",
                BoundedMessageProgress.allowsTransportExtension(17 * S, S, 17 * S, 17 * S, rect));
    }

    @Test public void completedPayloadUsesDecodeProgressAndAbsoluteCeiling() {
        var rect = new RectangleProgress();
        rect.start(6, 3840, 2160, 65_536, S);
        rect.payloadConsumed(65_536, 2 * S);
        rect.decodeProgress(1_000_000, 1, 14 * S);
        assertTrue(BoundedMessageProgress.allowsTransportExtension(20 * S, S, 2 * S, 0, rect));
        assertFalse(BoundedMessageProgress.allowsTransportExtension(29 * S, S, 2 * S, 0, rect));
        rect.decodeProgress(2_000_000, 2, 60 * S);
        assertTrue(BoundedMessageProgress.allowsTransportExtension(61 * S - 1, S, 2 * S, 0, rect));
        assertFalse(BoundedMessageProgress.allowsTransportExtension(61 * S, S, 2 * S, 0, rect));
    }

    @Test public void recentProgressIsSeparateFromAbsoluteResponseDeadline() {
        var rect = new RectangleProgress();
        rect.start(6, 3840, 2160, 8_388_608L, S);
        rect.payloadConsumed(1_000_000, 60 * S);
        assertTrue(BoundedMessageProgress.hasRecentProgress(61 * S, S, 60 * S, 60 * S,
                rect.snapshot(61 * S), 15 * S, 512));
        assertFalse(BoundedMessageProgress.allowsTransportExtension(61 * S, S, 60 * S, 60 * S, rect));
        assertFalse(BoundedMessageProgress.hasRecentProgress(75 * S, S, 74 * S, 0,
                rect.snapshot(75 * S), 15 * S, 512));
    }

    @Test public void idleAndProtocolHeaderFallbackAreBoundedWithoutRectangleEvidence() {
        var rect = new RectangleProgress();
        assertFalse(BoundedMessageProgress.allowsTransportExtension(10 * S, 0, 9 * S, 0, rect));
        assertFalse(BoundedMessageProgress.allowsTransportExtension(10 * S, 11 * S, 9 * S, 0, rect));
        assertTrue(BoundedMessageProgress.allowsTransportExtension(15 * S, S, S, S, rect));
        assertFalse(BoundedMessageProgress.allowsTransportExtension(16 * S, S, S, S, rect));
        assertFalse("unblocked reader alone is not evidence of progress",
                BoundedMessageProgress.allowsTransportExtension(60 * S, S, S, 0, rect));
        assertTrue(BoundedMessageProgress.allowsTransportExtension(60 * S, S, 59 * S, 0, rect));
        assertFalse(BoundedMessageProgress.allowsTransportExtension(61 * S, S, S, 0, rect));
        assertFalse("earlier recovery start cannot be extended by a new message",
                BoundedMessageProgress.allowsExtension(61 * S, 60 * S, S, 60 * S, 0,
                        rect.snapshot(61 * S), 15 * S, 60 * S, 512));
    }
}
