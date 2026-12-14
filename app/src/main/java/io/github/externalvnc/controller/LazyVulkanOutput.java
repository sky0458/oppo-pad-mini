package io.github.externalvnc.controller;

import io.github.externalvnc.common.FrameDelivery;
import io.github.externalvnc.common.PresentationContinuation;
import io.github.externalvnc.common.PresentationTimer;
import java.util.Objects;
import java.util.concurrent.Executor;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Supplier;

/** A Surface identity selects GPU before any producer operation. The first
 * prepared Lease opens it on the persistent worker; ordinary frames never open.
 * Failure is one-shot and requires a fresh Surface for CPU fallback. */
final class LazyVulkanOutput implements VulkanSurfaceProducer {
    private final NativeSurfaceGeometry crop;
    private final long stagingBytes;
    private final Function<VulkanAdmission, VulkanOpenResult> opener;
    private final BooleanSupplier availability;
    private final Consumer<String> fallback;
    private final Runnable invalidation, surfaceChanged;
    private final Consumer<String> lifecycle;
    private final SurfaceOperationGate surfaceAccess = new SurfaceOperationGate();
    private final AtomicBoolean failed = new AtomicBoolean();
    private volatile VulkanOutputOwner owner;
    private VulkanAdmission admitted;
    private volatile boolean retired;

    LazyVulkanOutput(NativeSurfaceGeometry crop, long stagingBytes,
                     Supplier<VulkanOpenResult> opener, Consumer<String> fallback, Runnable invalidation) {
        this(crop, stagingBytes, ignored -> opener.get(), fallback, invalidation, ignored -> { }, () -> true);
    }

    LazyVulkanOutput(NativeSurfaceGeometry crop, long stagingBytes,
                     Function<VulkanAdmission, VulkanOpenResult> opener, Consumer<String> fallback, Runnable invalidation,
                     Consumer<String> lifecycle, BooleanSupplier availability) {
        this(crop, stagingBytes, opener, fallback, invalidation, lifecycle, availability, invalidation);
    }

    LazyVulkanOutput(NativeSurfaceGeometry crop, long stagingBytes,
                     Function<VulkanAdmission, VulkanOpenResult> opener, Consumer<String> fallback, Runnable invalidation,
                     Consumer<String> lifecycle, BooleanSupplier availability, Runnable surfaceChanged) {
        this.surfaceChanged = Objects.requireNonNull(surfaceChanged);
        this.availability = Objects.requireNonNull(availability);
        this.lifecycle = Objects.requireNonNull(lifecycle);
        this.crop = Objects.requireNonNull(crop);
        this.stagingBytes = stagingBytes;
        this.opener = Objects.requireNonNull(opener);
        this.fallback = Objects.requireNonNull(fallback);
        this.invalidation = Objects.requireNonNull(invalidation);
    }

    @Override public Preparation tryPrepare(Executor worker, BooleanSupplier current) {
        return tryPrepare(worker, current, null);
    }

    @Override public Preparation tryPrepare(Executor worker, BooleanSupplier current, VulkanAdmission request) {
        if (retired || failed.get() || !current.getAsBoolean()) return Preparation.FAILED;
        var selected = owner;
        if (selected != null) return matchingOwner(selected, request);
        return prepareNew(worker, current, request);
    }

    private Preparation matchingOwner(VulkanOutputOwner selected, VulkanAdmission request) {
        return selected.state() == VulkanOutputOwner.State.ACTIVE && Objects.equals(request, admitted)
                ? Preparation.READY : Preparation.FAILED;
    }

    private Preparation prepareNew(Executor worker, BooleanSupplier current, VulkanAdmission request) {
        try {
            // The loader does not access Android's Surface. Do not make a
            // destroyed callback wait for dlopen, ABI checks or class loading.
            if (!availability.getAsBoolean()) return reject("GPU worker unavailable");
            if (!current.getAsBoolean()) return Preparation.FAILED;
            if (!surfaceAccess.enter()) return retired ? Preparation.FAILED : Preparation.BUSY;
            return bind(openAdmitted(request), worker, request, current);
        } catch (RuntimeException | LinkageError | OutOfMemoryError error) {
            return reject(error.getClass().getSimpleName() + ": " + error.getMessage());
        }
    }

    private VulkanOpenResult openAdmitted(VulkanAdmission request) {
        try {
            return retired ? null : opener.apply(request);
        } finally {
            surfaceAccess.leave();
        }
    }

    private Preparation bind(VulkanOpenResult attempt, Executor worker, VulkanAdmission request,
                             BooleanSupplier current) {
        if (attempt == null) return Preparation.FAILED;
        if (attempt.busy()) return retired ? Preparation.FAILED : Preparation.BUSY;
        if (attempt.replace()) {
            invalidate(surfaceChanged);
            return Preparation.FAILED;
        }
        var backend = attempt.backend();
        if (backend == null) return reject("GPU unavailable");
        admitted = request;
        owner = new VulkanOutputOwner(backend, crop, backend.stagingCapacity(stagingBytes), worker,
                PresentationTimer::schedule, System::nanoTime, () -> reject("GPU flight unconfirmed"),
                () -> invalidate(invalidation), () -> invalidate(surfaceChanged), surfaceAccess, lifecycle);
        if (retired || !current.getAsBoolean()) {
            owner.retire();
            return Preparation.FAILED;
        }
        return Preparation.READY;
    }

    @Override public PresentationContinuation start(FrameDelivery delivery, BooleanSupplier current) {
        VulkanOutputOwner selected = owner;
        if (retired || failed.get()) return Rejected.INSTANCE;
        if (selected == null) {
            reject("GPU producer not prepared");
            return Rejected.INSTANCE;
        }
        try {
            return selected.start(delivery, () -> !retired && current.getAsBoolean());
        } catch (RuntimeException | LinkageError | OutOfMemoryError error) {
            selected.fail();
            return Rejected.INSTANCE;
        }
    }

    @Override public VulkanOutputOwner.State state() {
        VulkanOutputOwner selected = owner;
        return selected == null ? null : selected.state();
    }

    @Override public void stopAdmission() {
        retired = true;
        surfaceAccess.seal();
    }

    @Override public void retire() {
        stopAdmission();
        surfaceAccess.awaitQuiescent();
        VulkanOutputOwner selected = owner;
        if (selected != null) selected.retire();
    }

    @Override public void fail() {
        VulkanOutputOwner selected = owner;
        // Once opened, only the owner's first retirement transition may
        // report failure. A late proof rejection cannot override invalidation.
        if (selected != null) selected.fail();
        else reject("GPU final proof rejected");
    }

    private void invalidate(Runnable notify) {
        if (retired || failed.get()) return;
        retired = true;
        // Never reopen this Surface or convert a later rejection of its old
        // Lease into a viewer-wide CPU fallback.
        notify.run();
    }

    private Preparation reject(String reason) {
        if (!retired && failed.compareAndSet(false, true)) fallback.accept(reason);
        return Preparation.FAILED;
    }
}
