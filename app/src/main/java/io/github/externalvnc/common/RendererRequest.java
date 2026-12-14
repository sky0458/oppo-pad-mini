package io.github.externalvnc.common;

/** Request, not a capability claim. Snapshot once for both wire and viewer in each transport. */
public enum RendererRequest {
    CPU_WINDOW, COMPAT_VULKAN, TRY_DIRECT;

    public boolean allowsVulkan() { return this != CPU_WINDOW; }
    public boolean triesMapped() { return this == TRY_DIRECT; }

    public static RendererRequest of(boolean vulkan, boolean direct) {
        return !vulkan ? CPU_WINDOW : direct ? TRY_DIRECT : COMPAT_VULKAN;
    }
}
