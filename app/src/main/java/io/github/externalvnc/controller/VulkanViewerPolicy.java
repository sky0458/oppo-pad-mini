package io.github.externalvnc.controller;

/** One opt-in decision shared by Pad and HDMI for this viewer instance.
 * A failed experiment is never automatically re-enabled by another output. */
final class VulkanViewerPolicy {
    private boolean initialized, enabled, compute;

    void initialize(boolean requested, boolean requestedCompute) {
        if (initialized) return;
        initialized = true;
        enabled = requested;
        compute = requested && requestedCompute;
    }

    boolean enabled() { return enabled; }
    boolean compute() { return enabled && compute; }
    void disable() { initialized = true; enabled = false; }
}
