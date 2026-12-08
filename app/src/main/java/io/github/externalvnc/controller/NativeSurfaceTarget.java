package io.github.externalvnc.controller;

import io.github.externalvnc.common.FrameDelivery;
import java.util.function.BooleanSupplier;

/** Immutable output identity; retirement drains a producer before Surface destruction returns.
 * No UI callbacks, scheduler locks or View access while holding this monitor. */
final class NativeSurfaceTarget {
    private final Object surface;
    private final NativeSurfaceGeometry crop;
    private boolean retired;

    NativeSurfaceTarget(Object surface, NativeSurfaceGeometry crop) {
        this.surface = surface;
        this.crop = crop;
    }

    synchronized long post(FrameDelivery delivery, BooleanSupplier current) {
        if (retired || !current.getAsBoolean()) return -1;
        long copied = delivery.applyNativeSurface(surface, crop.x(), crop.y(), crop.width(), crop.height());
        return copied < 0 ? -2 : copied;
    }

    synchronized void retire() { retired = true; }
}
