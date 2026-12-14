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
        int planLease(long capture, int x, int y, int width, int height, long[] destination);
        int begin(long base, long target, boolean seed);
        int uploadLease(long capture, int sourceX, int sourceY, int x, int y, int width, int height);
        default long sharedArenaBytes() { return 0; }
        default boolean supportsFusedUpload() { return false; }
        default boolean supportsSparseUpload() { return false; }
        default int planSparse(long capture, int x, int y, int width, int height, long[] destination) { return -1; }
        default int beginSparse(long capture) { return VulkanSurfaceSession.INVALID; }
        default int advanceSparse(long capture) { return VulkanSurfaceSession.INVALID; }
        default int uploadLease(long capture, int sourceX, int sourceY, int x, int y,
                                int width, int height, boolean finalBand) {
            return finalBand ? VulkanSurfaceSession.INVALID : uploadLease(capture, sourceX, sourceY, x, y, width, height);
        }
        int commit();
        int present();
        boolean acknowledgeLease(long capture);
        default boolean acknowledgeLease(long capture, long[] timing) { return acknowledgeLease(capture); }
        int retire();
        default boolean stats(long[] destination) { return false; }
    }

    enum Result { IDLE, PROGRESS, BUSY, APPLIED, UNCHANGED, FAILED }
    private enum Phase { PLAN, BEGIN, UPLOAD, COMMIT, PRESENT, ACK }

    private final Thread worker = Thread.currentThread();
    private final Backend backend;
    private final NativeSurfaceGeometry crop;
    private final long stagingBytes;
    private final boolean direct;
    private final boolean fusedUpload;
    private final boolean sparseUpload;
    private final long[] plan;
    private final VulkanFlightTiming timing;
    private boolean allocationReported;
    private FrameDelivery delivery;
    private long capture;
    private Phase phase;
    private int kind;
    private int nextRow;
    private int chunkRows;
    private boolean retired;
    private volatile boolean quarantined;

    VulkanLeasePump(Backend backend, NativeSurfaceGeometry crop, long stagingBytes) {
        this(backend, crop, stagingBytes, System::nanoTime);
    }

    VulkanLeasePump(Backend backend, NativeSurfaceGeometry crop, long stagingBytes, LongSupplier clock) {
        this.backend = Objects.requireNonNull(backend);
        timing = new VulkanFlightTiming(Objects.requireNonNull(clock));
        this.crop = Objects.requireNonNull(crop);
        direct = backend.sharedArenaBytes() > 0;
        if (!direct) crop.requireVulkanStaging(stagingBytes);
        this.stagingBytes = stagingBytes;
        fusedUpload = backend.supportsFusedUpload();
        sparseUpload = !direct && backend.supportsSparseUpload();
        plan = new long[sparseUpload ? VulkanSparsePlan.LENGTH : 6];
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
                case UPLOAD -> sparseUpload ? uploadSparse() : upload();
                case COMMIT -> transition(backend.commit(), Phase.PRESENT);
                case PRESENT -> transition(backend.present(), Phase.ACK);
                case ACK -> acknowledge(current);
        };
        timing.end(step.ordinal(), began, result);
        if (result == Result.APPLIED || result == Result.UNCHANGED) borrowed.recordGpuTiming(timing.sample(kind));
        return result;
    }

    private Result plan() {
        if (sparseUpload) return planSparse();
        kind = backend.planLease(capture, crop.x(), crop.y(), crop.width(), crop.height(), plan);
        if (kind == 0) {
            phase = Phase.ACK;
            return Result.PROGRESS;
        }
        if ((kind != 1 && kind != 2) || !VulkanBandPlan.valid(kind, plan, crop.width(), crop.height())) return fail();
        if (direct) {
            phase = Phase.PRESENT;
            return Result.PROGRESS;
        }
        nextRow = (int) plan[3];
        long rowBytes = (plan[4] - plan[2]) * 4;
        chunkRows = (int) Math.min(plan[5] - plan[3], stagingBytes / rowBytes);
        phase = Phase.BEGIN;
        return Result.PROGRESS;
    }

    private Result planSparse() {
        kind = backend.planSparse(capture, crop.x(), crop.y(), crop.width(), crop.height(), plan);
        if (!VulkanSparsePlan.valid(kind, plan, crop.width(), crop.height())) return fail();
        phase = kind == 0 ? Phase.ACK : Phase.BEGIN;
        return Result.PROGRESS;
    }

    private Result beginUpload() {
        if (!sparseUpload) return transition(backend.begin(plan[0], plan[1], kind == 2), Phase.UPLOAD);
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

    private Result uploadSparse() {
        int status = backend.advanceSparse(capture);
        if (sparseBusy(status)) return Result.BUSY;
        if (status == VulkanSurfaceSession.SPARSE_FINAL) {
            timing.markFused();
            phase = Phase.ACK;
        } else if (status != VulkanSurfaceSession.OK) return fail();
        return Result.PROGRESS;
    }

    private Result upload() {
        int x = (int) plan[2];
        int rows = Math.min(chunkRows, (int) plan[5] - nextRow);
        boolean finalBand = fusedUpload && nextRow + rows == plan[5];
        int status = backend.uploadLease(capture, crop.x() + x, crop.y() + nextRow,
                x, nextRow, (int) (plan[4] - plan[2]), rows, finalBand);
        if (status == VulkanSurfaceSession.BUSY) return Result.BUSY;
        if (status != VulkanSurfaceSession.OK) return fail();
        nextRow += rows;
        if (finalBand) {
            timing.markFused();
            phase = Phase.ACK;
        } else if (nextRow == plan[5]) phase = Phase.COMMIT;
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
        long bytes = plannedBytes();
        FrameDelivery completed = delivery;
        delivery = null;
        boolean confirmed = direct ? completed.recordDirectAcknowledgement(capture, kind != 0)
                : completed.recordGpuAcknowledgement(capture, bytes);
        if (!confirmed) return fail();
        return kind == 0 ? Result.UNCHANGED : Result.APPLIED;
    }

    private long plannedBytes() {
        if (direct || kind == 0) return 0;
        return sparseUpload ? plan[VulkanSparsePlan.BYTES] : (plan[4] - plan[2]) * (plan[5] - plan[3]) * 4;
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
