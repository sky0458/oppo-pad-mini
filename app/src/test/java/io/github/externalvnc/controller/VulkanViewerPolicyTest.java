package io.github.externalvnc.controller;

import org.junit.Test;
import static org.junit.Assert.*;

public class VulkanViewerPolicyTest {
    @Test public void defaultCpuAndFailureLatchCannotBeReenabledByHdmi() {
        var defaults = new VulkanViewerPolicy();
        assertFalse(defaults.enabled());
        defaults.initialize(false);
        defaults.initialize(true);
        assertFalse(defaults.enabled());
        var optedIn = new VulkanViewerPolicy();
        optedIn.initialize(true);
        assertTrue(optedIn.enabled());
        optedIn.disable();
        optedIn.initialize(true);
        assertFalse(optedIn.enabled());
    }
}
