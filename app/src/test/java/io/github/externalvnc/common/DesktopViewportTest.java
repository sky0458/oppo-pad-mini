package io.github.externalvnc.common;

import org.junit.Test;
import static org.junit.Assert.*;

public class DesktopViewportTest {
    @Test public void fitIgnoresBarsAndInvertsCursorCoordinatesInsideRemoteCrop() {
        DesktopViewport v = new DesktopViewport(800, 400, 400, 400, 200, 100, 400, 200, 0);
        assertFalse(v.contains(200, 99));
        assertTrue(v.contains(0, 100));
        assertFalse(v.contains(0, 300));
        assertEquals(200, v.remoteX(-30));
        assertEquals(299, v.remoteY(399));
        for (int x = v.x; x < v.x + v.width; x++) assertEquals(x, v.remoteX(v.localX(x)));
        for (int y = v.y; y < v.y + v.height; y++) assertEquals(y, v.remoteY(v.localY(y)));
    }

    @Test public void centerCropClampsDragToVisiblePartOfSource() {
        DesktopViewport v = new DesktopViewport(800, 400, 100, 100, 100, 50, 400, 100, 1);
        assertEquals(-150, v.left, 0);
        assertEquals(250, v.remoteX(-900));
        assertEquals(349, v.remoteX(500));
        assertEquals(50, v.remoteY(0));
        assertEquals(149, v.remoteY(100));
        assertEquals(300, v.remoteX(v.localX(300)));
    }

    @Test public void stretchFillsViewAndClipsStaleCropAfterDesktopResize() {
        DesktopViewport v = new DesktopViewport(201, 101, 600, 300, 100, 51, 400, 500, 2);
        assertEquals(100, v.remoteX(0));
        assertEquals(200, v.remoteX(599.5f));
        assertEquals(51, v.remoteY(0));
        assertEquals(100, v.remoteY(299.5f));
        assertFalse(new DesktopViewport(0, 0, 100, 100, 0, 0, 0, 0, 0).contains(20, 20));
    }
}
