package io.github.externalvnc.controller;

import io.github.externalvnc.common.FrameDelivery;
import io.github.externalvnc.common.PresentOutcome;
import io.github.externalvnc.common.PresentationContinuation;
import io.github.externalvnc.common.PresentationFlightRunner;
import java.util.concurrent.Executor;
import java.util.function.BooleanSupplier;

/** Cold attachment is one phase of the common runner, not a second release/timer loop. */
final class PreparedVulkanDelivery implements PresentationContinuation {
    private final FrameDelivery lease;
    private final NativeSurfaceTarget target;
    private final Executor worker;
    private final BooleanSupplier current;
    private final VulkanAdmission request;
    private PresentationContinuation attached;

    PreparedVulkanDelivery(FrameDelivery lease, NativeSurfaceTarget target, Executor worker, BooleanSupplier current) {
        this.lease = lease;
        this.target = target;
        this.worker = worker;
        this.current = current;
        request = VulkanAdmission.from(lease);
    }

    @Override public Step advance() {
        if (attached != null) return attached.advance();
        return switch (target.prepareGpuStep(worker, current, request)) {
            case BUSY -> Step.BUSY;
            case FAILED -> Step.FAILED;
            case READY -> attach();
        };
    }

    private Step attach() {
        if (!current.getAsBoolean()) return Step.FAILED;
        attached = target.continueWorker(lease, current);
        return attached == null ? Step.FAILED : Step.ATTACHED;
    }

    PresentOutcome result(PresentationFlightRunner.Completion complete) {
        if (!complete.applied())
            return complete.state() == PresentationFlightRunner.State.STALE ? PresentOutcome.STALE : PresentOutcome.FAILED;
        PresentOutcome proof = lease.gpuOutcome();
        if (proof.accepted()) return proof;
        cancel();
        return PresentOutcome.FAILED;
    }

    @Override public void cancel() {
        if (attached != null) attached.cancel();
        else target.failGpu();
    }
    @Override public void invalidate() {
        if (attached != null) attached.invalidate();
        else target.retire();
    }
    @Override public void abandon() {
        if (attached != null) attached.abandon();
        else target.retire();
    }
}
