package io.github.externalvnc.controller;

import io.github.externalvnc.common.FrameDelivery;
import java.util.Objects;
import java.util.function.BooleanSupplier;
import java.util.function.LongSupplier;

/**
 * Worker-confined, resumable single-Lease transaction. The caller owns the
 * scheduling and the Surface generation; this class never waits or schedules.
 * A failed transaction retires admission, not the actual WSI resources.
 * The caller must separately poll and close the native owner with proof.
 * The scheduler alone retires the borrowed FrameDelivery.
 */
final class VulkanLeasePump {
    interface Backend {
        VulkanAdmission.Route route();
        default int planDirect(long capture, int x, int y, int width, int height, long[] destination) { return -1; }
        default long sharedArenaBytes() { return 0; }
        default int planSparse(long capture, int x, int y, int width, int height, long[] destination) { return -1; }
        default int beginSparse(long capture) { return VulkanSurfaceSession.INVALID; }
        default int advanceSparse(long capture) { return VulkanSurfaceSession.INVALID; }
        default int prepareDirect(long capture) { return VulkanSurfaceSession.INVALID; }
        default int finishSparse(long capture) { return VulkanSurfaceSession.INVALID; }
        default boolean surfaceChanged() { return false; }
        int present();
        boolean acknowledgeLease(long capture);
        default boolean acknowledgeLease(long capture, long[] timing) { return acknowledgeLease(capture); }
        int retire();
        default boolean stats(long[] destination) { return false; }
    }

    enum Result { IDLE, PROGRESS, BUSY, APPLIED, UNCHANGED, FAILED }
    // COMMIT is an unused wire timing slot; do not renumber the schema.
    private enum Phase { PLAN, BEGIN, UPLOAD, COMMIT, PRESENT, ACK }

    private final Thread worker = Thread.currentThread();
    private final Backend backend;
    private final NativeSurfaceGeometry crop;
    private final long stagingBytes;
    private final boolean direct;
    private final long[] plan;
    private final VulkanFlightTiming timing;
    private boolean allocationReported;
    private FrameDelivery delivery;
    private long capture;
    private Phase phase;
    private int kind;
    private boolean retired;
    private volatile boolean quarantined;

    VulkanLeasePump(Backend backend, NativeSurfaceGeometry crop, long stagingBytes) {
        this(backend, crop, stagingBytes, System::nanoTime);
    }

    VulkanLeasePump(Backend backend, NativeSurfaceGeometry crop, long stagingBytes, LongSupplier clock) {
        this.backend = Objects.requireNonNull(backend);
        timing = new VulkanFlightTiming(Objects.requireNonNull(clock));
        this.crop = Objects.requireNonNull(crop);
        direct = Objects.requireNonNull(backend.route()) == VulkanAdmission.Route.DIRECT_MAPPED;
        if (direct) crop.requireVulkanCrop();
        else crop.requireVulkanStaging(stagingBytes);
        this.stagingBytes = stagingBytes;
        plan = new long[direct ? VulkanDirectPlan.LENGTH : VulkanSparsePlan.LENGTH];
    }

    /** Borrows the capture; its scheduler always owns finishAcknowledged. */
    boolean start(FrameDelivery candidate) {
        requireWorker();
        if (retired || quarantined || delivery != null || candidate == null) return false;
        long id = candidate.claimGpuCapture();
        if (id <= 0) return false;
        capture = id;
        delivery = candidate;
        phase = Phase.PLAN;
        reportAllocation(candidate);
        timing.reset();
        return true;
    }

    private void reportAllocation(FrameDelivery candidate) {
        if (allocationReported) return;
        allocationReported = true;
        // Cold-path only; actual VkMemoryRequirements used for allocation.
        long[] stats = new long[VulkanSurfaceSession.STATS_COUNT];
        if (!backend.stats(stats)) return;
        if (direct) candidate.recordSharedArena(backend.sharedArenaBytes());
        else candidate.recordGpuAllocation(stats[3], stats[4], stagingBytes, stats[5]);
    }

    /** CPU staging and arena publication never acquire or touch the Surface. */
    boolean mayAccessSurface() {
        return phase == Phase.PRESENT;
    }

    /** At most one backend operation per ordinary step; no spinning on BUSY. */
    Result advance(BooleanSupplier current) {
        requireWorker();
        if (quarantined) return fail();
        if (retired) return Result.FAILED;
        if (delivery == null) return Result.IDLE;
        try {
            if (!current.getAsBoolean()) return fail();
            return timedAdvance(current);
        } catch (RuntimeException | LinkageError failure) {
            try {
                fail();
            } catch (RuntimeException | LinkageError cleanup) {
                if (cleanup != failure) failure.addSuppressed(cleanup);
            }
            throw failure;
        }
    }

    private Result timedAdvance(BooleanSupplier current) {
        Phase step = phase;
        FrameDelivery borrowed = delivery;
        long began = timing.begin();
        Result result = switch (step) {
                case PLAN -> plan();
                case BEGIN -> beginUpload();
                case UPLOAD -> direct ? transition(backend.prepareDirect(capture), Phase.PRESENT) : stageSparse();
                case COMMIT -> throw new IllegalStateException("Reserved timing phase");
                case PRESENT -> direct ? transition(backend.present(), Phase.ACK) : finishSparse();
                case ACK -> acknowledge(current);
        };
        timing.end(step.ordinal(), began, result, step == Phase.UPLOAD && !direct);
        if (result == Result.APPLIED || result == Result.UNCHANGED) borrowed.recordGpuTiming(timing.sample(kind));
        return result;
    }

    private Result plan() {
        if (!direct) return planSparse();
        kind = backend.planDirect(capture, crop.x(), crop.y(), crop.width(), crop.height(), plan);
        if (!VulkanDirectPlan.valid(kind, plan, crop.width(), crop.height())) return fail();
        phase = kind == 0 ? Phase.ACK : Phase.UPLOAD;
        return Result.PROGRESS;
    }

    private Result planSparse() {
        kind = backend.planSparse(capture, crop.x(), crop.y(), crop.width(), crop.height(), plan);
        if (!VulkanSparsePlan.valid(kind, plan, crop.width(), crop.height())) return fail();
        phase = kind == 0 ? Phase.ACK : Phase.BEGIN;
        return Result.PROGRESS;
    }

    private Result beginUpload() {
        int status = backend.beginSparse(capture);
        if (sparseBusy(status)) return Result.BUSY;
        return transition(status, Phase.UPLOAD);
    }

    private boolean sparseBusy(int status) {
        boolean queued = status == VulkanSurfaceSession.SPARSE_QUEUE_BUSY;
        if (!queued && status != VulkanSurfaceSession.BUSY) return false;
        timing.sparseWait(queued, phase == Phase.BEGIN);
        return true;
    }

    private Result stageSparse() {
        int status = backend.advanceSparse(capture);
        if (sparseBusy(status)) return Result.BUSY;
        if (status == VulkanSurfaceSession.SPARSE_STAGED) phase = Phase.PRESENT;
        else if (status != VulkanSurfaceSession.OK) return fail();
        return Result.PROGRESS;
    }

    private Result finishSparse() {
        int status = backend.finishSparse(capture);
        if (sparseBusy(status)) return Result.BUSY;
        if (status != VulkanSurfaceSession.SPARSE_FINAL) return fail();
        timing.markFused();
        phase = Phase.ACK;
        return Result.PROGRESS;
    }

    private Result transition(int status, Phase next) {
        if (status == VulkanSurfaceSession.BUSY) return Result.BUSY;
        if (status != VulkanSurfaceSession.OK) return fail();
        phase = next;
        return Result.PROGRESS;
    }

    private Result acknowledge(BooleanSupplier current) {
        if (!backend.acknowledgeLease(capture, timing.nativeDestination()) || !current.getAsBoolean()) return fail();
        long bytes = direct || kind == 0 ? 0 : plan[VulkanSparsePlan.BYTES];
        FrameDelivery completed = delivery;
        delivery = null;
        boolean confirmed = direct ? completed.recordDirectAcknowledgement(capture, kind != 0)
                : completed.recordGpuAcknowledgement(capture, bytes);
        if (!confirmed) return fail();
        return kind == 0 ? Result.UNCHANGED : Result.APPLIED;
    }

    /** Stops admission even when idle; GPU resource retirement is separate. */
    void cancel() {
        requireWorker();
        fail();
    }

    private Result fail() {
        if (retired) return Result.FAILED;
        retired = true;
        delivery = null;
        backend.retire();
        return Result.FAILED;
    }

    /** Timer-thread rejection: no GPU calls, and no retained Java capture.
     * Scheduler invokes this only when no advance is executing. */
    void abandon() {
        delivery = null;
        quarantined = true;
    }

    private void requireWorker() {
        if (Thread.currentThread() != worker) throw new IllegalStateException("Foreign Vulkan worker");
    }
}
