package io.github.externalvnc.controller;

/** Native stats ABI v5: geometry is immutable for the selected owner.
 * Called only with the cold allocation snapshot; not per frame. */
final class VulkanGeometryDiagnostics {
    private VulkanGeometryDiagnostics() { }

    static String nativeGeometry(long owner, long[] stats) {
        return "owner=" + owner + " texture=" + stats[12] + "x" + stats[13]
                + " surfaceExtent=" + stats[14] + "x" + stats[15]
                + " swapchain=" + stats[16] + "x" + stats[17]
                + " currentTransform=" + stats[18] + " preTransform=" + stats[19]
                + " shaderTransform=" + stats[20];
    }

    static String route(VulkanAdmission.Route route, long arenaBytes) {
        if (route == VulkanAdmission.Route.DIRECT_MAPPED) return " leaseRoute=UVPP_V1 uploadRoute=NONE renderRoute=DIRECT_SSBO"
                + " sharedArenaBytes=" + arenaBytes + " stagingBytes=0 textureBytes=0";
        return " leaseRoute=SPARSE_V4 uploadRoute=COMPUTE stagingPixelOrder=NATIVE_BGRA stagingLayout=TILE_MAJOR";
    }
}
