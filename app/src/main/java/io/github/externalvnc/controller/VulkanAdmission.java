package io.github.externalvnc.controller;

import io.github.externalvnc.common.FrameDelivery;

/** Cold admission request for one immutable remote geometry, not the current global Arena. */
record VulkanAdmission(Route route, long transportEpoch, long geometryGeneration) {
    enum Route { DIRECT_MAPPED, COMPAT_SPARSE_COMPUTE }

    static VulkanAdmission from(FrameDelivery lease) {
        var metadata = lease.metadata();
        var route = lease.nativeBacking() == FrameDelivery.NativeBacking.DIRECT_MAPPED
                ? Route.DIRECT_MAPPED : Route.COMPAT_SPARSE_COMPUTE;
        return new VulkanAdmission(route, metadata.transportEpoch(), metadata.frameGeneration());
    }
}
