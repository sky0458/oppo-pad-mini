package io.github.externalvnc.controller;

import android.os.Looper;
import android.view.Surface;
import io.github.externalvnc.common.GpuPresentationTiming;
import java.nio.ByteBuffer;
import java.util.function.Consumer;

/**
 * Worker-confined JNI boundary for the experimental Vulkan output owner.
 * No UI, decoder or network dependency; no native pointer escapes into Java.
 * A busy close must be polled by the same worker. A blocked owner is retained.
 * Process-wide admission is retained until the same generation closes with Native proof.
 */
final class VulkanSurfaceSession implements VulkanOutputOwner.Backend {
    static final int OK = 0;
    static final int BUSY = 1;
    static final int RETIRED = 2;
    static final int BLOCKED = 3;
    static final int INVALID = 4;
    static final int SPARSE_FINAL = 5;
    static final int SPARSE_QUEUE_BUSY = 6;
    static final int STATS_COUNT = 21;
    private static final int WORKER_ABI = 18;

    private static final VulkanSurfaceAdmission ADMISSION = new VulkanSurfaceAdmission();
    private final Thread worker = Thread.currentThread();
    private final VulkanSurfaceAdmission.Ticket ticket;
    private final long stagingCapacity;
    private final long arenaBytes;
    private final boolean compute;
    private final Consumer<String> geometryLog;
    private long generation;

    private VulkanSurfaceSession(long generation, VulkanSurfaceAdmission.Ticket ticket, long stagingCapacity, boolean compute,
                                 Consumer<String> geometryLog, long arenaBytes) {
        this.generation = generation;
        this.ticket = ticket;
        this.arenaBytes = arenaBytes;
        this.stagingCapacity = arenaBytes > 0 ? 0 : stagingCapacity;
        this.compute = compute;
        this.geometryLog = geometryLog;
    }

    private static final class Loader {
        private static final boolean AVAILABLE = load();

        private static boolean load() {
            try {
                System.loadLibrary("external_vnc_vulkan");
                return acceptsAbi(nativeVersion());
            } catch (LinkageError | SecurityException unavailable) {
                return false;
            }
        }
    }

    static boolean acceptsAbi(int version) { return version == WORKER_ABI; }

    static boolean available() { return Loader.AVAILABLE; }

    /** The caller must exclusively own this Surface producer and be off UI. */
    static VulkanOpenResult open(Surface surface, NativeSurfaceGeometry crop, long stagingBytes, boolean compute,
                                     Consumer<String> geometryLog) {
        int width = crop.width(), height = crop.height();
        if (Looper.myLooper() == Looper.getMainLooper() || surface == null || !surface.isValid()
                || width <= 0 || height <= 0 || stagingBytes <= 0 || !available()) return VulkanOpenResult.UNAVAILABLE;
        var ticket = ADMISSION.tryClaim();
        if (ticket == null) return VulkanOpenResult.BUSY;
        var attempt = VulkanOpenPolicy.open(width, stagingBytes,
                capacity -> nativeOpen(surface, width, height, crop.bufferWidth(), crop.bufferHeight(),
                        capacity, compute));
        if (attempt.result() <= 0) {
            // Only the Native rollback code can release the exact ticket.
            // An exception or ambiguous negative keeps admission locked.
            if (attempt.rolledBack()) ticket.releaseProven();
            throw new IllegalStateException("Vulkan nativeOpen rejected: " + attempt.result()
                    + " stagingCapacity=" + attempt.capacity() + " compute=" + compute);
        }
        long arenaBytes = nativeArenaBytes(attempt.result());
        if (arenaBytes < 0) throw new IllegalStateException("Vulkan arena ownership uncertain");
        return VulkanOpenResult.ready(new VulkanSurfaceSession(attempt.result(), ticket,
                payloadCapacity(attempt.capacity(), compute), compute, geometryLog, arenaBytes));
    }

    static long payloadCapacity(long allocation, boolean compute) { return allocation - (compute ? 1024 : 0); }

    @Override public long stagingCapacity(long requested) { return stagingCapacity; }

    private boolean owned() {
        return Thread.currentThread() == worker && generation > 0;
    }

    @Override public int begin(long base, long target, boolean seed) {
        return owned() ? nativeBegin(generation, base, target, seed) : INVALID;
    }

    /** Synchronous copy into mapped staging. Caller owns input and may reuse it
     * after return. Buffer offsets are explicit; JNI sees the start of buffer. */
    int upload(int x, int y, int width, int height, int stride, ByteBuffer pixels, int length) {
        if (!owned() || !VulkanLeaseArguments.upload(pixels, length)) return INVALID;
        return nativeUpload(generation, x, y, width, height, stride, pixels, length);
    }

    /** Direct immutable CPU Lease -> mapped GPU staging; no Java pixel buffer. */
    @Override public boolean supportsFusedUpload() { return true; }

    /** Successful ABI-18 admission proves the complete V4 bridge before allocating. */
    @Override public boolean supportsSparseUpload() { return arenaBytes == 0; }
    @Override public long sharedArenaBytes() { return arenaBytes; }

    @Override public int uploadLease(long capture, int sourceX, int sourceY, int x, int y, int width, int height) {
        return uploadLease(capture, sourceX, sourceY, x, y, width, height, false);
    }

    @Override public int uploadLease(long capture, int sourceX, int sourceY, int x, int y,
                                     int width, int height, boolean finalBand) {
        if (!owned() || !VulkanLeaseArguments.band(capture, sourceX, sourceY, x, y, width, height)) return INVALID;
        return nativeUploadLease(generation, capture, sourceX, sourceY, x, y, width, height, finalBand);
    }

    /** Fixed schema: base, target, crop-relative left/top/right/bottom. */
    @Override public int planLease(long capture, int x, int y, int width, int height, long[] destination) {
        if (!owned() || !VulkanLeaseArguments.plan(capture, x, y, width, height, destination, 6)) return -1;
        return nativePlanLease(generation, capture, x, y, width, height, destination);
    }

    /** ABI-18 sparse route. No mid-capture downgrade to V1. */
    @Override public int planSparse(long capture, int x, int y, int width, int height, long[] destination) {
        if (!owned() || !VulkanLeaseArguments.plan(capture, x, y, width, height,
                destination, VulkanSparsePlan.LENGTH)) return -1;
        return nativePlanSparse(generation, capture, x, y, width, height, destination);
    }

    @Override public int beginSparse(long capture) {
        return owned() && capture > 0 ? nativeBeginSparse(generation, capture) : INVALID;
    }

    @Override public int advanceSparse(long capture) {
        return owned() && capture > 0 ? nativeAdvanceSparse(generation, capture) : INVALID;
    }

    /** Actual committed/submitted versions are checked in Native. */
    @Override public boolean acknowledgeLease(long capture) {
        return acknowledgeLease(capture, null);
    }

    @Override public boolean acknowledgeLease(long capture, long[] timing) {
        return owned() && capture > 0 && (timing == null || timing.length == GpuPresentationTiming.LENGTH)
                && nativeAckLease(generation, capture, timing);
    }

    private int step(int operation) { return owned() ? nativeStep(generation, operation) : INVALID; }
    int poll() { return step(0); }
    @Override public int commit() { return step(1); }
    int abort() { return step(2); }
    @Override public int present() { return step(3); }
    @Override public int retire() { return step(4); }

    /** No blocking wait and no false release on BUSY/BLOCKED. */
    @Override public int tryClose() {
        int result = step(5);
        if (result == OK) {
            generation = 0;
            if (!ticket.releaseProven()) return BLOCKED;
        }
        return result;
    }

    /** Reuse caller-owned array: versions, bytes, format, validity, pending work. */
    @Override public boolean stats(long[] destination) {
        if (!owned() || destination == null || destination.length != STATS_COUNT
                || !nativeStats(generation, destination)) return false;
        geometryLog.accept(VulkanGeometryDiagnostics.nativeGeometry(generation, destination)
                + " workerAbi=" + WORKER_ABI + VulkanGeometryDiagnostics.route(arenaBytes, compute));
        return true;
    }

    private static native int nativeVersion();
    private static native long nativeArenaBytes(long generation);
    private static native long nativeOpen(Surface surface, int width, int height, int bufferWidth,
                                          int bufferHeight, long stagingBytes, boolean compute);
    private static native int nativeBegin(long generation, long base, long target, boolean seed);
    private static native int nativeUpload(long generation, int x, int y, int width, int height,
                                           int stride, ByteBuffer pixels, int length);
    private static native int nativeUploadLease(long generation, long capture,
            int sourceX, int sourceY, int x, int y, int width, int height, boolean finalBand);
    private static native int nativePlanLease(long generation, long capture,
            int x, int y, int width, int height, long[] destination);
    private static native int nativePlanSparse(long generation, long capture,
            int x, int y, int width, int height, long[] destination);
    private static native int nativeBeginSparse(long generation, long capture);
    private static native int nativeAdvanceSparse(long generation, long capture);
    private static native boolean nativeAckLease(long generation, long capture, long[] timing);
    private static native int nativeStep(long generation, int operation);
    private static native boolean nativeStats(long generation, long[] destination);
}
