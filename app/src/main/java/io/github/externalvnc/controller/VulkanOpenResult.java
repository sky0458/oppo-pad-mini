package io.github.externalvnc.controller;

/** Admission BUSY is distinct from an unavailable or failed GPU producer. */
record VulkanOpenResult(VulkanOutputOwner.Backend backend, boolean busy) {
    static final VulkanOpenResult BUSY = new VulkanOpenResult(null, true);
    static final VulkanOpenResult UNAVAILABLE = new VulkanOpenResult(null, false);

    static VulkanOpenResult ready(VulkanOutputOwner.Backend backend) {
        return new VulkanOpenResult(java.util.Objects.requireNonNull(backend), false);
    }
}
