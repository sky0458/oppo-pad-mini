package io.github.externalvnc.controller;

import org.junit.Test;
import static org.junit.Assert.*;

public class VulkanGeometryDiagnosticsTest {
    @Test public void sameDimensionsCannotAliasDifferentDisplayOrRotation() {
        var identity = new VulkanDisplayIdentity(3, 1);
        assertFalse(identity.differs(3, 1));
        assertTrue(identity.differs(3, 3));
        assertTrue(identity.differs(7, 1));
        assertTrue(identity.differs(3, 0));
        assertEquals(new VulkanDisplayIdentity(-1, -1), VulkanDisplayIdentity.capture(null));
    }

    @Test public void geometryUsesIndependentNativeFields() {
        long[] stats = new long[VulkanSurfaceSession.STATS_COUNT];
        long[] geometry = {3840, 2160, 3840, 2160, 2160, 3840, 2, 2, 2};
        System.arraycopy(geometry, 0, stats, 12, geometry.length);
        assertEquals("owner=7 texture=3840x2160 surfaceExtent=3840x2160 swapchain=2160x3840"
                + " currentTransform=2 preTransform=2 shaderTransform=2",
                VulkanGeometryDiagnostics.nativeGeometry(7, stats));
    }
}
