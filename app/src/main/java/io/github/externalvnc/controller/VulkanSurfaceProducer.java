package io.github.externalvnc.controller;

import io.github.externalvnc.common.FrameDelivery;
import io.github.externalvnc.common.PresentationContinuation;
import java.util.concurrent.Executor;
import java.util.function.BooleanSupplier;

/** Exclusive producer selection, independent of the Android view and Lease owner. */
interface VulkanSurfaceProducer {
    default boolean prepare(Executor worker, BooleanSupplier current) { return current.getAsBoolean(); }
    PresentationContinuation start(FrameDelivery delivery, BooleanSupplier current);
    void retire();
    default void fail() { retire(); }
    VulkanOutputOwner.State state();

    enum Rejected implements PresentationContinuation {
        INSTANCE;
        @Override public Step advance() { return Step.FAILED; }
        @Override public void cancel() { }
        @Override public void abandon() { }
    }
}
