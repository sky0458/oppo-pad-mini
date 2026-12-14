package io.github.externalvnc.controller;

import io.github.externalvnc.common.FrameDelivery;
import io.github.externalvnc.common.PresentationContinuation;
import java.util.concurrent.Executor;
import java.util.function.BooleanSupplier;

/** Exclusive producer selection, independent of the Android view and Lease owner. */
interface VulkanSurfaceProducer {
    enum Preparation { READY, BUSY, FAILED }
    default Preparation tryPrepare(Executor worker, BooleanSupplier current) {
        return current.getAsBoolean() ? Preparation.READY : Preparation.FAILED;
    }
    default Preparation tryPrepare(Executor worker, BooleanSupplier current, VulkanAdmission request) {
        return tryPrepare(worker, current);
    }
    default boolean prepare(Executor worker, BooleanSupplier current) {
        return tryPrepare(worker, current) == Preparation.READY;
    }
    PresentationContinuation start(FrameDelivery delivery, BooleanSupplier current);
    /** Pre-seal a planned transition before touching the View/BufferQueue. */
    default void stopAdmission() { }
    void retire();
    default void fail() { retire(); }
    VulkanOutputOwner.State state();

    enum Rejected implements PresentationContinuation {
        INSTANCE;
        @Override public Step advance() { return Step.FAILED; }
        @Override public void cancel() { }
        @Override public void invalidate() { }
        @Override public void abandon() { }
    }
}
