package io.github.externalvnc.controller;

import io.github.externalvnc.common.FrameDelivery;
import io.github.externalvnc.common.PresentationContinuation;
import java.util.concurrent.Executor;
import java.util.function.BooleanSupplier;

/** Immutable output identity; retirement drains a producer before Surface destruction returns.
 * No UI callbacks, scheduler locks or View access while holding this monitor. */
final class NativeSurfaceTarget {
    private final Object surface;
    private final NativeSurfaceGeometry crop;
    private final VulkanSurfaceProducer gpu;
    private volatile boolean retired;
    private FrameDelivery.SurfaceWindow window;

    NativeSurfaceTarget(Object surface, NativeSurfaceGeometry crop) {
        this(surface, crop, null);
    }

    /** Only for an exclusively GPU-selected Surface; CPU post remains forbidden. */
    NativeSurfaceTarget(Object surface, NativeSurfaceGeometry crop, VulkanSurfaceProducer gpu) {
        this.surface = surface;
        this.crop = crop;
        this.gpu = gpu;
    }

    boolean usesGpu() { return gpu != null; }
    boolean isRetired() { return retired; }

    VulkanOutputOwner.State gpuState() { return gpu == null ? null : gpu.state(); }

    boolean prepareGpu(Executor worker, BooleanSupplier current) {
        return prepareGpuStep(worker, current) == VulkanSurfaceProducer.Preparation.READY;
    }

    VulkanSurfaceProducer.Preparation prepareGpuStep(Executor worker, BooleanSupplier current) {
        return prepareGpuStep(worker, current, null);
    }

    VulkanSurfaceProducer.Preparation prepareGpuStep(Executor worker, BooleanSupplier current, VulkanAdmission request) {
        if (gpu == null || retired) return VulkanSurfaceProducer.Preparation.FAILED;
        return gpu.tryPrepare(worker, () -> !retired && current.getAsBoolean(), request);
    }

    void failGpu() { if (gpu != null && !retired) gpu.fail(); }

    PresentationContinuation continueWorker(FrameDelivery delivery, BooleanSupplier current) {
        if (gpu == null) return null;
        return gpu.start(delivery, () -> !retired && current.getAsBoolean());
    }

    synchronized long post(FrameDelivery delivery, BooleanSupplier current) {
        if (gpu != null || retired || !current.getAsBoolean()) return -1;
        long copied = -1;
        try {
            if (window == null) {
                window = delivery.openNativeWindow(surface, crop.width(), crop.height());
                // Opening a window can block. Recheck identity before the first native
                // write, without adding a callback on the cached-window steady path.
                if (retired || !current.getAsBoolean()) return -1;
            }
            copied = window == null
                    ? delivery.applyNativeSurface(surface, crop.x(), crop.y(), crop.width(), crop.height())
                    : delivery.applyNativeWindow(window, crop.x(), crop.y(), crop.width(), crop.height());
            return copied < 0 ? -2 : copied;
        } finally {
            // An exception is an unconfirmed post too. Do not retain a window
            // whose buffer state is unknown after the native operation.
            if (copied < 0) closeWindow();
        }
    }

    void stopAdmission() {
        // Release-store before any View reconfiguration or BufferQueue replacement.
        retired = true;
        if (gpu != null) gpu.stopAdmission();
    }

    void retire() {
        long started = System.nanoTime();
        // Publish retirement intent before waiting for the current producer.
        // The monitor still drains any post already admitted before retirement.
        stopAdmission();
        // GPU retirement drains only an admitted synchronous step, not a fence.
        if (gpu != null) {
            gpu.retire();
            return;
        }
        synchronized (this) {
            var previous = window;
            window = null;
            if (previous != null) previous.retire(System.nanoTime() - started);
        }
    }

    private void closeWindow() {
        var previous = window;
        window = null;
        if (previous != null) previous.close();
    }
}
