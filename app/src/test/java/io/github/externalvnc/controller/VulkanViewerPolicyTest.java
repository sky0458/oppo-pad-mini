package io.github.externalvnc.controller;

import org.junit.Test;
import static org.junit.Assert.*;

public class VulkanViewerPolicyTest {
    @Test public void explicitCpuSelectionCannotBeReenabledByHdmi() {
        var policy = new VulkanViewerPolicy();
        assertFalse(policy.enabled());
        policy.initialize(false);
        policy.initialize(true);
        assertFalse(policy.enabled());
    }

    @Test public void vulkanSelectionIsSharedAndFailureLatchesCpu() {
        var policy = new VulkanViewerPolicy();
        policy.initialize(true);
        policy.initialize(false);
        assertTrue(policy.enabled());
        policy.disable();
        policy.initialize(true);
        assertFalse(policy.enabled());
    }

    @Test public void failureBeforeInitializationCannotBeOverridden() {
        var policy = new VulkanViewerPolicy();
        policy.disable();
        policy.initialize(true);
        assertFalse(policy.enabled());
    }
}
