package io.github.externalvnc.controller;

import io.github.externalvnc.common.FrameDelivery;
import io.github.externalvnc.common.PresentationContinuation;
import io.github.externalvnc.common.PresentationTimer;
import java.util.Objects;
import java.util.concurrent.Executor;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.Supplier;

/** A Surface identity selects GPU before any producer operation. The first
 * prepared Lease opens it on the persistent worker; ordinary frames never open.
 * Failure is one-shot and requires a fresh Surface for CPU fallback. */
final class LazyVulkanOutput implements VulkanSurfaceProducer {
    private final NativeSurfaceGeometry crop;
    private final long stagingBytes;
    private final Supplier<VulkanOpenResult> opener;
    private final Consumer<String> fallback;
    private final Runnable invalidation;
    private final AtomicBoolean failed = new AtomicBoolean();
    private volatile VulkanOutputOwner owner;
    private volatile boolean retired;

    LazyVulkanOutput(NativeSurfaceGeometry crop, long stagingBytes,
                     Supplier<VulkanOpenResult> opener, Consumer<String> fallback, Runnable invalidation) {
        this.crop = Objects.requireNonNull(crop);
        this.stagingBytes = stagingBytes;
        this.opener = Objects.requireNonNull(opener);
        this.fallback = Objects.requireNonNull(fallback);
        this.invalidation = Objects.requireNonNull(invalidation);
    }

    @Override public synchronized Preparation tryPrepare(Executor worker, BooleanSupplier current) {
        if (retired || failed.get() || !current.getAsBoolean()) return Preparation.FAILED;
        if (owner != null)
            return owner.state() == VulkanOutputOwner.State.ACTIVE ? Preparation.READY : Preparation.FAILED;
        try {
            return openOwner(worker, current);
        } catch (RuntimeException | LinkageError | OutOfMemoryError error) {
            return reject(error.getClass().getSimpleName() + ": " + error.getMessage());
        }
    }

    /** Called only while tryPrepare holds the cold-path ownership monitor. */
    private Preparation openOwner(Executor worker, BooleanSupplier current) {
        var attempt = opener.get();
        if (attempt.busy()) return Preparation.BUSY;
        var backend = attempt.backend();
        if (backend == null) return reject("GPU unavailable");
        owner = new VulkanOutputOwner(backend, crop, backend.stagingCapacity(stagingBytes), worker,
                PresentationTimer::schedule, System::nanoTime, () -> reject("GPU flight unconfirmed"),
                this::invalidated);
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

    @Override public void retire() {
        retired = true;
        VulkanOutputOwner selected;
        synchronized (this) { selected = owner; }
        if (selected != null) selected.retire();
    }

    @Override public void fail() {
        VulkanOutputOwner selected = owner;
        // Once opened, only the owner's first retirement transition may
        // report failure. A late proof rejection cannot override invalidation.
        if (selected != null) selected.fail();
        else reject("GPU final proof rejected");
    }

    private void invalidated() {
        if (retired || failed.get()) return;
        retired = true;
        // Never reopen this Surface or convert a later rejection of its old
        // Lease into a viewer-wide CPU fallback.
        invalidation.run();
    }

    private Preparation reject(String reason) {
        if (!retired && failed.compareAndSet(false, true)) fallback.accept(reason);
        return Preparation.FAILED;
    }
}
