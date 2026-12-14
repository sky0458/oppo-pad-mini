package io.github.externalvnc.controller;

/** Admission BUSY is distinct from an unavailable or failed GPU producer. */
record VulkanOpenResult(VulkanOutputOwner.Backend backend, boolean busy, boolean replace) {
    static final VulkanOpenResult BUSY = new VulkanOpenResult(null, true, false);
    static final VulkanOpenResult UNAVAILABLE = new VulkanOpenResult(null, false, false);

    static final VulkanOpenResult REPLACE = new VulkanOpenResult(null, false, true);

    static VulkanOpenResult ready(VulkanOutputOwner.Backend backend) {
        return new VulkanOpenResult(java.util.Objects.requireNonNull(backend), false, false);
    }
}
