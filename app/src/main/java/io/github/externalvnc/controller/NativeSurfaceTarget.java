package io.github.externalvnc.controller;

import io.github.externalvnc.common.FrameDelivery;
import java.util.function.BooleanSupplier;

/** Immutable output identity; retirement drains a producer before Surface destruction returns.
 * No UI callbacks, scheduler locks or View access while holding this monitor. */
final class NativeSurfaceTarget {
    private final Object surface;
    private final NativeSurfaceGeometry crop;
    private boolean retired;
    private FrameDelivery.SurfaceWindow window;

    NativeSurfaceTarget(Object surface, NativeSurfaceGeometry crop) {
        this.surface = surface;
        this.crop = crop;
    }

    synchronized long post(FrameDelivery delivery, BooleanSupplier current) {
        if (retired || !current.getAsBoolean()) return -1;
        if (window == null) window = delivery.openNativeWindow(surface, crop.width(), crop.height());
        long copied = window == null
                ? delivery.applyNativeSurface(surface, crop.x(), crop.y(), crop.width(), crop.height())
                : delivery.applyNativeWindow(window, crop.x(), crop.y(), crop.width(), crop.height());
        if (copied < 0) closeWindow();
        return copied < 0 ? -2 : copied;
    }

    void retire() {
        long started = System.nanoTime();
        synchronized (this) {
            retired = true;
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
