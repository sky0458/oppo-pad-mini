package io.github.externalvnc.controller;

/** One opt-in decision shared by Pad and HDMI for this viewer instance.
 * A failed experiment is never automatically re-enabled by another output. */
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
