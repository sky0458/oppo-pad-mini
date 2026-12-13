package io.github.externalvnc.controller;

/** One Vulkan Compute decision shared by Pad and HDMI for this viewer.
 * Explicit CPU selection and failed GPU admission cannot be overridden by another output. */
final class VulkanViewerPolicy {
    private boolean initialized, enabled;

    void initialize(boolean requested) {
        if (initialized) return;
        initialized = true;
        enabled = requested;
    }

    boolean enabled() { return enabled; }
    void disable() { initialized = true; enabled = false; }
}
