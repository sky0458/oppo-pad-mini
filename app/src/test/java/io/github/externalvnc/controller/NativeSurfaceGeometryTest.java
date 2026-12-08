package io.github.externalvnc.controller;

import io.github.externalvnc.common.DesktopViewport;
import org.junit.Test;
import static org.junit.Assert.*;

public class NativeSurfaceGeometryTest {
    @Test public void fitUsesFullRemotePixelsAndLetterboxes() {
        var v = new DesktopViewport(3840, 2160, 1920, 1200, 0, 0, 0, 0, 0);
        assertEquals(new NativeSurfaceGeometry(0, 0, 3840, 2160, 0, 60, 1920, 1080),
                NativeSurfaceGeometry.of(v, 1920, 1200));
    }
    @Test public void fillAndDisplayCropNeverReadOutsideRemoteGeometry() {
        var v = new DesktopViewport(4740, 2160, 1920, 1080, 3840, 0, 900, 1440, 1);
        var g = NativeSurfaceGeometry.of(v, 1920, 1080);
        assertNotNull(g);
        assertEquals(3840, g.x());
        assertEquals(900, g.width());
        assertTrue(g.y() > 0);
        assertTrue(g.y() + g.height() <= 1440);
        assertEquals(1920, g.outputWidth());
        assertEquals(1080, g.outputHeight());
    }
    @Test public void zeroSizeNeverAdmitsOutput() {
        var v = new DesktopViewport(3840, 2160, 0, 0, 0, 0, 0, 0, 0);
        assertNull(NativeSurfaceGeometry.of(v, 0, 0));
    }
}
