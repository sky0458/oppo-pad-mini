package io.github.externalvnc.controller;

import org.junit.Test;
import static org.junit.Assert.*;

public class VulkanViewerPolicyTest {
    @Test public void defaultCpuAndFailureLatchCannotBeReenabledByHdmi() {
        var defaults = new VulkanViewerPolicy();
        assertFalse(defaults.enabled());
        defaults.initialize(false, true);
        defaults.initialize(true, true);
        assertFalse(defaults.enabled());
        var optedIn = new VulkanViewerPolicy();
        optedIn.initialize(true, true);
        assertTrue(optedIn.enabled());
        optedIn.disable();
        optedIn.initialize(true, true);
        assertFalse(optedIn.enabled());
        assertFalse(optedIn.compute());
    }

    @Test public void selectedRouteIsImmutableAndComputeRequiresGpu() {
        var p = new VulkanViewerPolicy();
        p.initialize(true, false);
        p.initialize(true, true);
        assertTrue(p.enabled());
        assertFalse(p.compute());
        var q = new VulkanViewerPolicy();
        q.initialize(true, true);
        assertTrue(q.compute());
        q.disable();
        assertFalse(q.compute());
    }
}
