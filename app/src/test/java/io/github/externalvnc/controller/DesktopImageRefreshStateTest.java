package io.github.externalvnc.controller;

import io.github.externalvnc.common.FrameRefreshState;
import org.junit.Test;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

public class DesktopImageRefreshStateTest {
    @Test public void refreshPreservesOverlayAndOnlyChangedStallRequestsRedraw() {
        var image = new DesktopImage();
        assertFalse(image.updateRefreshState(FrameRefreshState.REFRESHING));
        assertFalse(image.frameStalled);
        assertTrue(image.updateRefreshState(FrameRefreshState.STALLED));
        assertTrue(image.frameStalled);
        assertFalse(image.updateRefreshState(FrameRefreshState.STALLED));
        assertFalse(image.updateRefreshState(FrameRefreshState.REFRESHING));
        assertTrue(image.frameStalled);
        assertTrue(image.updateRefreshState(FrameRefreshState.CURRENT));
        assertFalse(image.frameStalled);
        assertFalse(image.updateRefreshState(FrameRefreshState.CURRENT));
    }
}
