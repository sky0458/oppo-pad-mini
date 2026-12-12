package io.github.externalvnc.controller;

import io.github.externalvnc.common.FrameDelivery;
import io.github.externalvnc.common.PresentationContinuation;
import java.util.function.BooleanSupplier;

/** Connects the actual GPU pump to the scheduler's common continuation contract.
 * The Surface owner is independent and must be retired before producer changes. */
final class VulkanWorkerContinuation implements PresentationContinuation {
    private final VulkanLeasePump pump;
    private final BooleanSupplier current;

    private VulkanWorkerContinuation(VulkanLeasePump pump, BooleanSupplier current) {
        this.pump = pump;
        this.current = current;
    }

    static VulkanWorkerContinuation start(VulkanLeasePump pump, FrameDelivery delivery, BooleanSupplier current) {
        return pump.start(delivery) ? new VulkanWorkerContinuation(pump, current) : null;
    }

    @Override public Step advance() {
        return switch (pump.advance(current)) {
            case PROGRESS -> Step.PROGRESS;
            case BUSY -> Step.BUSY;
            case APPLIED, UNCHANGED -> Step.APPLIED;
            case FAILED, IDLE -> Step.FAILED;
        };
    }

    @Override public void cancel() { pump.cancel(); }

    @Override public void abandon() { pump.abandon(); }
}
