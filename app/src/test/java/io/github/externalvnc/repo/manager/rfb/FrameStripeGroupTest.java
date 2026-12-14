package io.github.externalvnc.repo.manager.rfb;

import static io.github.externalvnc.repo.manager.rfb.FrameStripeGroup.Change.COMPLETED;
import static io.github.externalvnc.repo.manager.rfb.FrameStripeGroup.Change.OTHER;
import static io.github.externalvnc.repo.manager.rfb.FrameStripeGroup.Change.STARTED;
import static org.junit.Assert.*;

import org.junit.Test;

public class FrameStripeGroupTest {
    private static final int HEIGHT = 2160;
    private static final long SLOT = FrameStripeGroup.WINDOW_NS;
    private static final FrameUpdateEvidence.Band TOP = new FrameUpdateEvidence.Band(0, 1080);
    private static final FrameUpdateEvidence.Band BOTTOM = new FrameUpdateEvidence.Band(1080, 2160);

    @Test public void twoUpdatesForOneImageReleaseOneCompleteVersion() {
        var stripes = new FrameStripeGroup();
        assertEquals(STARTED, stripes.record(TOP, HEIGHT, 1));
        assertTrue(stripes.blocked(SLOT));
        assertEquals(COMPLETED, stripes.record(BOTTOM, HEIGHT, SLOT));
        assertFalse(stripes.blocked(SLOT));
        assertEquals(STARTED, stripes.record(TOP, HEIGHT, 2 * SLOT));
        assertEquals(0, stripes.wakeAt());
        assertTrue(stripes.blocked(12 * SLOT));
        assertEquals(COMPLETED, stripes.record(BOTTOM, HEIGHT, 12 * SLOT));
        assertFalse(stripes.blocked(12 * SLOT));
    }

    @Test public void independentDamageAndGeometryChangesCannotWaitForOldStripes() {
        var stripes = new FrameStripeGroup();
        assertEquals(OTHER, stripes.record(new FrameUpdateEvidence.Band(44, 76), HEIGHT, 1));
        assertEquals(STARTED, stripes.record(TOP, HEIGHT, 2));
        assertEquals(2 + SLOT, stripes.wakeAt());
        assertFalse(stripes.blocked(2 + SLOT));
        assertEquals(STARTED, stripes.record(TOP, HEIGHT, 3 + SLOT));
        assertEquals(OTHER, stripes.record(null, HEIGHT, 4 + SLOT));
        assertFalse(stripes.blocked(4 + SLOT));
        stripes.record(TOP, HEIGHT, 5 + SLOT);
        stripes.reset();
        assertFalse(stripes.blocked(5 + SLOT));
    }

    @Test public void fullReplacementSupersedesAConfirmedIncompleteGroup() {
        var stripes = new FrameStripeGroup();
        stripes.record(TOP, HEIGHT, 1);
        stripes.record(BOTTOM, HEIGHT, 2);
        stripes.record(TOP, HEIGHT, 3);
        assertTrue(stripes.blocked(2 * SLOT));
        assertEquals(OTHER, stripes.record(new FrameUpdateEvidence.Band(0, HEIGHT), HEIGHT, 2 * SLOT));
        assertFalse(stripes.blocked(2 * SLOT));
    }
}
