package io.github.externalvnc.controller;

import io.github.externalvnc.common.FrameDelivery.NativeBacking;
import io.github.externalvnc.common.RendererRequest;

/** One Vulkan Compute decision shared by Pad and HDMI for this viewer.
 * Explicit CPU selection and failed GPU admission cannot be overridden by another output. */
final class VulkanViewerPolicy {
    private boolean initialized, enabled;
    private long epoch;
    private NativeBacking backing = NativeBacking.HEAP;

    void initialize(boolean requested) {
        if (initialized) return;
        initialized = true;
        enabled = requested;
    }

    void bind(RendererRequest request, long transport, NativeBacking next) {
        if (transport != epoch || next != backing && next == NativeBacking.DIRECT_MAPPED) {
            // A genuinely new mapped geometry is a distinct admission, not a repeat on
            // the failed compatibility producer. Ordinary Surface changes keep fallback.
            enabled = request.allowsVulkan();
        }
        epoch = transport;
        backing = next;
    }

    boolean enabled() { return enabled; }
    void disable() { initialized = true; enabled = false; }
}
