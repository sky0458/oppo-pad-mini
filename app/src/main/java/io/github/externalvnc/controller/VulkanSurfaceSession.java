package io.github.externalvnc.controller;

import android.os.Looper;
import android.view.Surface;
import io.github.externalvnc.common.GpuPresentationTiming;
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
    static final int SPARSE_STAGED = 7;
    static final int STATS_COUNT = 21;
    private static final int WORKER_ABI = 19;

    private static final VulkanSurfaceAdmission ADMISSION = new VulkanSurfaceAdmission();
    private final Thread worker = Thread.currentThread();
    private final VulkanSurfaceAdmission.Ticket ticket;
    private final long stagingCapacity;
    private final long arenaBytes;
    private final VulkanAdmission request;
    private final Consumer<String> geometryLog;
    private long generation;

    private VulkanSurfaceSession(long generation, VulkanSurfaceAdmission.Ticket ticket, long stagingCapacity, VulkanAdmission request,
                                 Consumer<String> geometryLog, long arenaBytes) {
        this.generation = generation;
        this.ticket = ticket;
        this.arenaBytes = arenaBytes;
        this.stagingCapacity = stagingCapacity;
        this.request = request;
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
    static VulkanOpenResult open(Surface surface, NativeSurfaceGeometry crop, long stagingBytes,
                                 Consumer<String> geometryLog, VulkanAdmission request) {
        if (!surfaceReady(surface, request)) return VulkanOpenResult.UNAVAILABLE;
        var ticket = ADMISSION.tryClaim();
        if (ticket == null) return VulkanOpenResult.BUSY;
        boolean direct = request.route() == VulkanAdmission.Route.DIRECT_MAPPED;
        var attempt = direct ? new VulkanOpenPolicy.Attempt(openNative(surface, crop, 0, request), 0)
                : VulkanOpenPolicy.open(crop.width(), stagingBytes, capacity -> openNative(surface, crop, capacity, request));
        if (attempt.result() <= 0) return reject(ticket, attempt, geometryLog, request);
        long arenaBytes = nativeArenaBytes(attempt.result());
        if (arenaBytes < 0 || direct != (arenaBytes > 0))
            throw new IllegalStateException("Vulkan arena ownership uncertain");
        long payload = direct ? 0 : payloadCapacity(attempt.capacity());
        return VulkanOpenResult.ready(new VulkanSurfaceSession(attempt.result(), ticket, payload, request, geometryLog, arenaBytes));
    }

    private static boolean surfaceReady(Surface surface, VulkanAdmission request) {
        return request != null && Looper.myLooper() != Looper.getMainLooper() && surface != null
                && surface.isValid() && available();
    }

    private static VulkanOpenResult reject(VulkanSurfaceAdmission.Ticket ticket, VulkanOpenPolicy.Attempt attempt,
                                           Consumer<String> geometryLog, VulkanAdmission request) {
        // An ambiguous negative retains admission. Only proven native rollback releases it.
        if (attempt.rolledBack()) ticket.releaseProven();
        geometryLog.accept("wsiAdmission=REJECTED route=" + request.route() + " nativeStatus=" + attempt.result()
                + " stagingCapacity=" + attempt.capacity() + scope(request));
        if (attempt.result() == -214) return VulkanOpenResult.REPLACE;
        throw new IllegalStateException("Vulkan nativeOpen rejected: " + attempt.result() + " route=" + request.route());
    }

    private static long openNative(Surface surface, NativeSurfaceGeometry crop, long capacity, VulkanAdmission request) {
        return nativeOpen(surface, crop.width(), crop.height(), crop.bufferWidth(), crop.bufferHeight(), capacity,
                request.route() == VulkanAdmission.Route.DIRECT_MAPPED, request.transportEpoch(), request.geometryGeneration());
    }

    private static String scope(VulkanAdmission request) {
        return " transport=" + request.transportEpoch() + " geometryGeneration=" + request.geometryGeneration();
    }

    static long payloadCapacity(long allocation) { return allocation - 1024; }

    @Override public VulkanAdmission.Route route() { return request.route(); }
    @Override public long stagingCapacity(long requested) { return stagingCapacity; }
    @Override public long sharedArenaBytes() { return arenaBytes; }

    private boolean owned() {
        return Thread.currentThread() == worker && generation > 0;
    }

    /** Fixed direct schema: base, target, crop-relative left/top/right/bottom. */
    @Override public int planDirect(long capture, int x, int y, int width, int height, long[] destination) {
        if (!owned() || !VulkanLeaseArguments.plan(capture, x, y, width, height, destination, VulkanDirectPlan.LENGTH)) return -1;
        return nativePlanDirect(generation, capture, x, y, width, height, destination);
    }

    /** Sparse V4 compatibility route. No mid-capture downgrade to V1. */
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

    @Override public int prepareDirect(long capture) {
        return owned() && capture > 0 ? nativePrepareDirect(generation, capture) : INVALID;
    }

    @Override public int finishSparse(long capture) {
        return owned() && capture > 0 ? nativeFinishSparse(generation, capture) : INVALID;
    }

    @Override public boolean surfaceChanged() { return owned() && nativeSurfaceChanged(generation); }

    /** Actual committed/submitted versions are checked in Native. */
    @Override public boolean acknowledgeLease(long capture) {
        return acknowledgeLease(capture, null);
    }

    @Override public boolean acknowledgeLease(long capture, long[] timing) {
        return owned() && capture > 0 && (timing == null || timing.length == GpuPresentationTiming.LENGTH)
                && nativeAckLease(generation, capture, timing);
    }

    private int step(int operation) { return owned() ? nativeStep(generation, operation) : INVALID; }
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
                + " workerAbi=" + WORKER_ABI + scope(request) + VulkanGeometryDiagnostics.route(request.route(), arenaBytes));
        return true;
    }

    private static native int nativeVersion();
    private static native long nativeArenaBytes(long generation);
    private static native long nativeOpen(Surface surface, int width, int height, int bufferWidth,
                                          int bufferHeight, long stagingBytes, boolean direct, long transport, long geometry);
    private static native int nativePlanDirect(long generation, long capture,
            int x, int y, int width, int height, long[] destination);
    private static native int nativePlanSparse(long generation, long capture,
            int x, int y, int width, int height, long[] destination);
    private static native int nativeBeginSparse(long generation, long capture);
    private static native int nativeAdvanceSparse(long generation, long capture);
    private static native int nativePrepareDirect(long generation, long capture);
    private static native int nativeFinishSparse(long generation, long capture);
    private static native boolean nativeSurfaceChanged(long generation);
    private static native boolean nativeAckLease(long generation, long capture, long[] timing);
    private static native int nativeStep(long generation, int operation);
    private static native boolean nativeStats(long generation, long[] destination);
}
