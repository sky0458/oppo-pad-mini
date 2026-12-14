package io.github.externalvnc.repo.manager.rfb;

import static io.github.externalvnc.repo.manager.rfb.FrameStripeGroup.Change.COMPLETED;
import static io.github.externalvnc.repo.manager.rfb.FrameStripeGroup.Change.EXTENDED;
import static io.github.externalvnc.repo.manager.rfb.FrameStripeGroup.Change.OBSERVED;
import static io.github.externalvnc.repo.manager.rfb.FrameStripeGroup.Change.OTHER;
import static io.github.externalvnc.repo.manager.rfb.FrameStripeGroup.Change.STARTED;
import static org.junit.Assert.*;

import org.junit.Test;

public class FrameStripeGroupTest {
    private static final int HEIGHT = 2160;
    private static final long SLOT = FrameStripeGroup.WINDOW_NS;
    private static final FrameUpdateEvidence.Band TOP = new FrameUpdateEvidence.Band(0, 1080);
    private static final FrameUpdateEvidence.Band BOTTOM = new FrameUpdateEvidence.Band(1080, 2160);

    @Test public void repeatedIndependentTopDamageNeverBlocksAFrameOrArmsAWake() {
        var stripes = new FrameStripeGroup();
        // #369 saw recurring full width top damage, but no completed group.
        for (long t = 1; t < 20 * SLOT; t += SLOT / 3) {
            assertEquals(OBSERVED, stripes.record(TOP, HEIGHT, t));
            assertEquals(0, stripes.wakeAt());
            assertFalse(stripes.blocked(t));
        }
    }

    @Test public void learnedContiguousStripesReleaseOneCompleteVersion() {
        var stripes = new FrameStripeGroup();
        learn(stripes);
        assertEquals(STARTED, stripes.record(TOP, HEIGHT, SLOT));
        assertEquals(2 * SLOT, stripes.wakeAt());
        assertTrue(stripes.blocked(SLOT + 1));
        assertEquals(EXTENDED, stripes.record(new FrameUpdateEvidence.Band(1080, 1560), HEIGHT, SLOT + 2));
        assertEquals(2 * SLOT, stripes.wakeAt());
        assertEquals(COMPLETED, stripes.record(new FrameUpdateEvidence.Band(1560, 2160), HEIGHT, SLOT + 3));
        assertFalse(stripes.blocked(SLOT + 3));
    }

    @Test public void repeatedTopCannotStretchDeadlineAndExpiryDemotesCadence() {
        var stripes = new FrameStripeGroup();
        learn(stripes);
        assertEquals(STARTED, stripes.record(TOP, HEIGHT, SLOT));
        assertEquals(STARTED, stripes.record(TOP, HEIGHT, 2 * SLOT - 1));
        assertEquals(2 * SLOT, stripes.wakeAt());
        assertFalse(stripes.blocked(2 * SLOT));
        assertEquals(OBSERVED, stripes.record(TOP, HEIGHT, 2 * SLOT));
        assertFalse(stripes.blocked(2 * SLOT));
    }

    @Test public void aDifferentLeadingHeightDoesNotUseOldEvidence() {
        var stripes = new FrameStripeGroup();
        learn(stripes);
        assertEquals(OBSERVED, stripes.record(new FrameUpdateEvidence.Band(0, 720), HEIGHT, SLOT));
        assertEquals(0, stripes.wakeAt());
        assertFalse(stripes.blocked(SLOT));
        assertEquals(COMPLETED, stripes.record(new FrameUpdateEvidence.Band(720, 2160), HEIGHT, SLOT + 1));
        assertEquals(STARTED, stripes.record(new FrameUpdateEvidence.Band(0, 720), HEIGHT, SLOT + 2));
        assertEquals(OBSERVED, stripes.record(TOP, HEIGHT, SLOT + 3));
        assertFalse(stripes.blocked(SLOT + 3));
    }

    @Test public void unrelatedDamageAndGeometryChangesCannotWaitForOldStripes() {
        var stripes = new FrameStripeGroup();
        learn(stripes);
        assertEquals(STARTED, stripes.record(TOP, HEIGHT, 3));
        assertEquals(OTHER, stripes.record(null, HEIGHT, 4));
        assertFalse(stripes.blocked(4));
        assertEquals(OBSERVED, stripes.record(TOP, HEIGHT, 5));
        assertEquals(COMPLETED, stripes.record(BOTTOM, HEIGHT, 6));
        stripes.reset();
        assertEquals(OBSERVED, stripes.record(TOP, HEIGHT, 7));
        assertFalse(stripes.blocked(7));
    }

    @Test public void fullReplacementSupersedesAConfirmedIncompleteGroup() {
        var stripes = new FrameStripeGroup();
        learn(stripes);
        assertEquals(STARTED, stripes.record(TOP, HEIGHT, 3));
        assertTrue(stripes.blocked(4));
        assertEquals(OTHER, stripes.record(new FrameUpdateEvidence.Band(0, HEIGHT), HEIGHT, 5));
        assertFalse(stripes.blocked(5));
    }

    private static void learn(FrameStripeGroup stripes) {
        assertEquals(OBSERVED, stripes.record(TOP, HEIGHT, 1));
        assertFalse(stripes.blocked(1));
        assertEquals(0, stripes.wakeAt());
        assertEquals(COMPLETED, stripes.record(BOTTOM, HEIGHT, 2));
    }
}
