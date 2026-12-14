package io.github.externalvnc.repo.manager.rfb.codec;

import java.nio.ByteBuffer;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Native data-plane candidate. Reader owns begin/decode/commit; renderer owns one Lease.
 * Direct buffers are borrowed only for the synchronous call. No Java framebuffer is allocated.
 * The caller must retire the transport on failure, and acknowledge only after output application.
 * This API is not selected by RfbClient until all negotiated encodings and handoff are integrated.
 */
public final class NativeFrameSession implements AutoCloseable {
    private static final boolean AVAILABLE = available();
    private static final boolean STORE_V1 = storeAvailable();
    private static final boolean TIMING_V1 = timingAvailable();

    private static boolean timingAvailable() {
        if (!AVAILABLE) return false;
        try { return nativeTimingVersion() == 1; }
        catch (LinkageError | SecurityException unavailable) { return false; }
    }

    /** Current calling thread only; not elapsed time, frequency or total process CPU. */
    public static long threadCpuNanos() { return TIMING_V1 ? nativeThreadCpuNanos() : -1; }

    private static boolean storeAvailable() {
        if (!AVAILABLE) return false;
        try { return nativeStoreVersion() == 1; }
        catch (LinkageError | SecurityException unavailable) { return false; }
    }
    private final AtomicLong handle;
    // One native lease at a time. Reuse the small JNI telemetry buffer for the
    // owner's lifetime, and consume it before finishing that lease.
    private final long[] surfaceStages = new long[7];

    private static boolean available() {
        if (!NativePixelBridge.available()) return false;
        try { return nativeFrameVersion() == 7; }
        catch (LinkageError | SecurityException unavailable) { return false; }
    }

    private NativeFrameSession(long id) { handle = new AtomicLong(id); }

    public static long requiredBytes(int width, int height, int tileWidth, int tileHeight, int outputStride) {
        if (!AVAILABLE) return -1;
        return nativeRequired(width, height, tileWidth, tileHeight, outputStride);
    }

    public static long requiredBytes(int width, int height, int tileWidth, int tileHeight, int outputStride,
                                     boolean incremental) {
        if (!incremental) return requiredBytes(width, height, tileWidth, tileHeight, outputStride);
        return STORE_V1 ? nativeRequiredMode(width, height, tileWidth, tileHeight, outputStride) : -1;
    }

    public static NativeFrameSession open(long session, long transport, long geometry, int width, int height,
                                          int tileWidth, int tileHeight, int outputStride,
                                          long pixelBudget, long codecBudget) {
        if (!AVAILABLE) return null;
        long id = nativeCreate(session, transport, geometry, width, height, tileWidth, tileHeight,
                outputStride, pixelBudget, codecBudget, true);
        return id > 0 ? new NativeFrameSession(id) : null;
    }

    public static NativeFrameSession open(long session, long transport, long geometry, int width, int height,
                                          int tileWidth, int tileHeight, int outputStride,
                                          long pixelBudget, long codecBudget, boolean incremental) {
        if (!incremental) return open(session, transport, geometry, width, height, tileWidth, tileHeight,
                outputStride, pixelBudget, codecBudget);
        if (!STORE_V1) return null;
        long id = nativeCreateMode(session, transport, geometry, width, height, tileWidth, tileHeight,
                outputStride, pixelBudget, codecBudget);
        return id > 0 ? new NativeFrameSession(id) : null;
    }

    /** The optional ABI belongs to a newly created transport, never its current Surface. */
    static final class ArenaSelection {
        private static final boolean AVAILABLE = available();
        private ArenaSelection() { }

        private static boolean available() {
            if (!NativeFrameSession.AVAILABLE) return false;
            try { return nativeArenaVersion() == 2; }
            catch (LinkageError | SecurityException unavailable) { return false; }
        }

        static boolean availableFor(int tw, int th, int stride) {
            return AVAILABLE && tw == 64 && th == 32 && stride == 0;
        }

        static long required(int w, int h, int tw, int th, int stride, boolean incremental) {
            return availableFor(tw, th, stride)
                    ? nativeRequiredUvpp(w, h, tw, th, stride, incremental) : -1;
        }
        static long bytes(long handle) { return AVAILABLE ? Math.max(0, nativeSharedArenaBytes(handle)) : 0; }

        static long open(long session, long transport, long geometry, int w, int h, int tw, int th,
                         int stride, long pixel, long codec, boolean incremental, int policy) {
            return nativeCreateUvpp(session, transport, geometry, w, h, tw, th, stride, pixel, codec,
                    incremental, policy);
        }

        private static native int nativeArenaVersion();
        private static native long nativeRequiredUvpp(int w, int h, int tw, int th, int stride, boolean incremental);
        private static native long nativeCreateUvpp(long session, long transport, long geometry, int w, int h,
                                                    int tw, int th, int stride, long pixelBudget, long codecBudget,
                                                    boolean incremental, int policy);
        static int admission(NativeFrameSession session) { return AVAILABLE ? nativeArenaAdmission(session.handle.get()) : -1; }

        private static native long nativeSharedArenaBytes(long id);
        private static native int nativeArenaAdmission(long id);
    }

    public long sharedArenaBytes() {
        return ArenaSelection.bytes(handle.get());
    }

    /** Production wire selection is frozen before negotiation. Legacy APIs remain reference. */
    static final class CodecSelection {
        private static final int VERSION = version();
        private CodecSelection() { }

        private static int version() {
            if (!AVAILABLE) return 0;
            try {
                int v = nativeCodecVersion();
                return v == 1 || v == 2 ? v : 0;
            } catch (LinkageError | SecurityException unavailable) { return 0; }
        }

        static NativeFrameSession open(long session, long transport, long geometry, int width, int height,
                                       int tw, int th, int stride, long pixel, long codec, boolean incremental, boolean preferArena) {
            String requested = System.getProperty("externalvnc.nativeCodec", "TUNED_HASHED");
            int policy = switch (requested) {
                case "REFERENCE" -> 0;
                case "TUNED_DIRECT" -> 1;
                case "TUNED_HASHED" -> 2;
                default -> -1;
            };
            if (policy < 0) return null;
            if (VERSION == 0) return NativeFrameSession.open(session, transport, geometry, width, height, tw, th, stride,
                    pixel, codec, incremental);
            // Older extension supports tuned direct but not hashed. Choose once,
            // before native admission; actual native policy is logged separately.
            int admitted = VERSION == 1 ? Math.min(policy, 1) : policy;
            long id = preferArena ? ArenaSelection.open(session, transport, geometry, width, height, tw, th, stride,
                    pixel, codec, incremental, admitted)
                    : nativeCreateCodec(session, transport, geometry, width, height, tw, th, stride,
                            pixel, codec, incremental, admitted);
            return id > 0 ? new NativeFrameSession(id) : null;
        }

        static String label(long id) {
            if (VERSION == 0) return "REFERENCE_LEGACY";
            return switch ((int) nativeCodecPolicy(id)) {
                case 0 -> "REFERENCE";
                case 1 -> "TUNED_DIRECT";
                case 2 -> "TUNED_HASHED";
                default -> "UNAVAILABLE";
            };
        }
    }

    public String codecPolicy() { return CodecSelection.label(handle.get()); }

    public boolean storeStats(long[] destination) {
        return STORE_V1 && destination != null && (destination.length == 16 || destination.length == 26)
                && nativeStoreStats(handle.get(), destination);
    }

    /** Busy leases are retryable without invalidating the transport codec history. */
    public boolean tryResize(long generation, int width, int height, int tileWidth, int tileHeight,
                             int stride, long pixelBudget) {
        return checked(nativeResize(handle.get(), generation, width, height, tileWidth, tileHeight,
                stride, pixelBudget)) == 0;
    }

    public void begin() { checked(nativeBegin(handle.get())); }

    /** Reader-only fixed-size snapshot; false leaves the destination untouched. */
    public boolean mvsStats(long[] destination) {
        return destination != null && destination.length == 32 && nativeMvsStats(handle.get(), destination);
    }

    /** Reader-owned opt-in sampling; telemetry failure does not abort the transport. */
    public boolean setMvsProfiling(boolean enabled) { return nativeProfileEnable(handle.get(), enabled); }

    /** Preserve older profile prefixes and expose strip and worker counts when requested. */
    public boolean mvsProfileStats(long[] destination) {
        return destination != null && (destination.length == 40 || destination.length == 52 || destination.length == 56 || destination.length == 58) && nativeProfileStats(handle.get(), destination);
    }

    /** Returns the number of pixel positions updated by this packet, not changed color equality. */
    public long mvs(int x, int y, int width, int height, ByteBuffer input, int length) {
        return checked(nativePacket(handle.get(), x, y, width, height, input, length));
    }

    public void raw(int x, int y, int width, int height, int format, ByteBuffer input, int length) {
        checked(nativeRaw(handle.get(), x, y, width, height, format, input, length));
    }

    public void copyRect(int sourceX, int sourceY, int x, int y, int width, int height) {
        checked(nativeCopy(handle.get(), sourceX, sourceY, x, y, width, height));
    }

    public long commit(boolean complete) { return checked(nativeCommit(handle.get(), complete)); }

    /** Zero means a private initial update, not a publishable baseline. */
    long commitAuto() { return checked(nativeCommitAuto(handle.get())); }

    /** Sequence in high bits, conservative changed-block flag in low bit.
     * Older libraries retain original notification behavior. */
    long commitAutoDamage() { return DamageCommit.commit(this); }

    /** Optional, lazily negotiated JNI extension; the base transaction API
     * remains usable with older Native libraries. */
    private static final class DamageCommit {
        private static final boolean V1 = available();

        private DamageCommit() { }

        private static boolean available() {
            if (!AVAILABLE) return false;
            try { return nativeDamageVersion() == 1; }
            catch (LinkageError | SecurityException unavailable) { return false; }
        }

        static long commit(NativeFrameSession session) {
            if (V1) return session.checked(nativeCommitAutoDamage(session.handle.get()));
            long sequence = session.commitAuto();
            return sequence == 0 ? 0 : Math.addExact(Math.multiplyExact(sequence, 2), 1);
        }

        private static native int nativeDamageVersion();
        private static native long nativeCommitAutoDamage(long id);
    }

    public void abort() { nativeAbort(handle.get()); }

    public Lease acquire(long outputGeneration) {
        long id = nativeAcquire(handle.get(), outputGeneration);
        return id > 0 ? new Lease(id, surfaceStages) : null;
    }

    private long checked(long result) {
        if (result >= 0) return result;
        abort();
        throw new IllegalStateException("Native frame transaction failed: " + result);
    }

    @Override public void close() {
        long id = handle.getAndSet(0);
        if (id != 0) nativeClose(id);
    }

    /** One reference per Surface lifecycle; handle never escapes this class.
     * The output target serializes posting and retirement. This monitor also
     * prevents native pointer use after close even if a caller violates that contract. */
    public static final class Window implements AutoCloseable {
        private long handle;

        private Window(long handle) { this.handle = handle; }

        public static Window open(Object surface, int width, int height) {
            if (!AVAILABLE) return null;
            long id = nativeOpenWindow(surface, width, height);
            return id == 0 ? null : new Window(id);
        }

        private synchronized long apply(long lease, int x, int y, int w, int h, long[] stages) {
            return handle == 0 ? -1 : nativeApplyWindow(lease, handle, x, y, w, h, stages);
        }

        @Override public synchronized void close() {
            long id = handle;
            handle = 0;
            if (id != 0) nativeCloseWindow(id);
        }
    }

    /** Output identity must change when the target allocation, stride or format changes. */
    public static final class Lease implements AutoCloseable {
        private long handle;
        private boolean successful, cpuAttempted, gpuClaimed, gpuAcknowledged;
        private long surfaceBufferBytes;
        private final long[] surfaceStages;

        private Lease(long id, long[] surfaceStages) {
            handle = id;
            this.surfaceStages = surfaceStages;
        }

        public synchronized long sequence() { return nativeSequence(handle); }

        /** Claim once, before any CPU application. Native remains the final proof authority. */
        public synchronized long claimGpuCapture() {
            if (handle == 0 || cpuAttempted || gpuClaimed) return 0;
            gpuClaimed = true;
            return handle;
        }

        public synchronized boolean recordGpuAcknowledgement(long capture) {
            if (handle == 0 || handle != capture || !gpuClaimed || gpuAcknowledged) return false;
            gpuAcknowledged = true;
            return true;
        }

        /** Copies changed tiles into a caller-owned writable native-order ARGB direct buffer. */
        public synchronized long apply(ByteBuffer destination, int strideBytes) {
            if (gpuClaimed) return -1;
            cpuAttempted = true;
            try {
                if (handle == 0 || destination == null || !destination.isDirect() || destination.isReadOnly()) {
                    return recordApply(-1);
                }
                return recordApply(nativeApply(handle, destination, strideBytes));
            } catch (RuntimeException | Error failure) {
                successful = false;
                throw failure;
            }
        }

        /** Android mutable software ARGB_8888 Bitmap, owned by the output thread. */
        public synchronized long applyBitmap(Object bitmap, int width, int height) {
            if (gpuClaimed) return -1;
            cpuAttempted = true;
            try {
                return recordApply(handle == 0 ? -1 : nativeApplyBitmap(handle, bitmap, width, height));
            } catch (RuntimeException | Error failure) {
                successful = false;
                throw failure;
            }
        }

        /** Synchronous NativeWindow lock/dirty restore/post. No intermediate framebuffer. */
        public synchronized long applySurface(Object surface, int x, int y, int width, int height) {
            if (gpuClaimed) return -1;
            cpuAttempted = true;
            try {
                long packed = handle == 0 ? -1 : nativeApplySurface(handle, surface, x, y, width, height, surfaceStages);
                return recordPackedSurface(packed);
            } catch (RuntimeException | Error failure) {
                successful = false;
                throw failure;
            }
        }

        public synchronized long applyWindow(Window window, int x, int y, int width, int height) {
            if (gpuClaimed) return -1;
            cpuAttempted = true;
            try {
                return recordPackedSurface(handle == 0 || window == null ? -1
                        : window.apply(handle, x, y, width, height, surfaceStages));
            } catch (RuntimeException | Error failure) {
                successful = false;
                throw failure;
            }
        }

        private long recordPackedSurface(long packed) {
            surfaceBufferBytes = packed < 0 ? 0 : packed >>> 32;
            return recordApply(packed < 0 ? packed : packed & 0xffffffffL);
        }

        public synchronized long surfaceBufferBytes() { return surfaceBufferBytes; }

        /** ABI 4 stage sample: plan/acquire/lock/copy/post ns, requested/expanded area.
         * Read only after a positive surface apply and before lease finish. */
        public synchronized long surfaceStage(int stage) { return surfaceStages[stage]; }

        private long recordApply(long bytes) {
            successful = bytes >= 0;
            return bytes;
        }

        public synchronized boolean finish(boolean applied) {
            long id = handle;
            handle = 0;
            boolean confirmed = gpuClaimed ? gpuAcknowledged : successful;
            return id != 0 && nativeFinish(id, applied && confirmed) == 0 && (!applied || confirmed);
        }

        @Override public void close() { finish(false); }
    }

    private static native int nativeFrameVersion();
    private static native int nativeStoreVersion();
    private static native int nativeCodecVersion();
    private static native long nativeCreateCodec(long session, long transport, long geometry, int w, int h,
                                                 int tw, int th, int stride, long pixel, long codec,
                                                 boolean incremental, int policy);
    private static native long nativeCodecPolicy(long id);
    private static native int nativeTimingVersion();
    private static native long nativeThreadCpuNanos();
    private static native long nativeRequiredMode(int w, int h, int tw, int th, int stride);
    private static native long nativeCreateMode(long session, long transport, long geometry, int w, int h,
                                                int tw, int th, int stride, long pixelBudget, long codecBudget);
    private static native boolean nativeStoreStats(long id, long[] destination);
    private static native long nativeRequired(int w, int h, int tw, int th, int stride);
    private static native long nativeCreate(long session, long transport, long geometry, int w, int h,
                                            int tw, int th, int stride, long pixelBudget, long codecBudget,
                                            boolean optimized);
    private static native long nativeResize(long id, long generation, int w, int h, int tw, int th,
                                            int stride, long pixelBudget);
    private static native boolean nativeMvsStats(long id, long[] destination);
    private static native boolean nativeProfileEnable(long id, boolean enabled);
    private static native boolean nativeProfileStats(long id, long[] destination);
    private static native long nativeBegin(long id);
    private static native long nativePacket(long id, int x, int y, int w, int h, ByteBuffer input, int length);
    private static native long nativeRaw(long id, int x, int y, int w, int h, int format, ByteBuffer input, int length);
    private static native long nativeCopy(long id, int sx, int sy, int x, int y, int w, int h);
    private static native long nativeCommit(long id, boolean complete);
    private static native long nativeCommitAuto(long id);
    private static native long nativeAbort(long id);
    private static native long nativeClose(long id);
    private static native long nativeAcquire(long id, long output);
    private static native long nativeSequence(long id);
    private static native long nativeApply(long id, ByteBuffer destination, int strideBytes);
    private static native long nativeApplyBitmap(long id, Object bitmap, int width, int height);
    private static native long nativeApplySurface(long id, Object surface, int x, int y, int width, int height,
                                                  long[] stages);
    private static native long nativeOpenWindow(Object surface, int width, int height);
    private static native void nativeCloseWindow(long window);
    private static native long nativeApplyWindow(long lease, long window, int x, int y, int width, int height,
                                                 long[] stages);
    private static native long nativeFinish(long id, boolean applied);
}
