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
}
