package io.github.externalvnc.service;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import io.github.externalvnc.common.FrameMetadata;
import io.github.externalvnc.common.FrameSyncState;
import org.junit.Test;

public class FrameSyncCoordinatorTest {
    @Test public void readyOutputRequiresTrustedBaselineAfterRecoveryOrGeometryChange() {
        var sync = new FrameSyncCoordinator();
        var tainted = FrameMetadata.trusted(1, 1, 1, 10, 10, true, true, false, 0);
        assertFalse(tainted.framebufferCompleteTrusted());
        assertFalse(FrameMetadata.trusted(1, 1, 1, 10, 10, false, false, true, 0).framebufferCompleteTrusted());
        assertFalse(sync.onFrameApplied(1, 1, tainted.framebufferCompleteTrusted(), 10));
        assertTrue(sync.needsBaseline(1));
        assertTrue(sync.onFrameApplied(1, 2, true, 20));
        assertFalse(sync.needsBaseline(1));
        assertTrue(sync.needsBaseline(2));
        assertTrue(sync.onFrameApplied(2, 1, true, 30));
        assertEquals(2, sync.appliedGeneration());

        sync.setRecoveryFlags(false, true);
        assertTrue(sync.needsBaseline(2));
        assertTrue(sync.onFrameApplied(2, 2, true, 40));
        sync.setRecoveryFlags(true, false);
        assertTrue(sync.onFrameApplied(2, 3, true, 50));
        assertFalse(sync.isRecoveryInProgress());
        assertFalse(sync.onFrameApplied(2, 4, true, 60));
        assertEquals(50, sync.synchronizedAt());
        assertEquals(FrameSyncState.SYNCED, sync.sync());
    }
}
