package io.github.externalvnc.repo.manager.rfb.codec;

import io.github.externalvnc.repo.manager.rfb.codec.ard.mvs.MvsPacketReader;
import java.io.IOException;
import java.io.InterruptedIOException;
import java.nio.ByteBuffer;
import java.util.concurrent.TimeUnit;

/** Reader-owned geometry and wire reservation, separate from persistent decoder streams. */
final class NativeWireGeometry implements AutoCloseable {
    record Spec(int width, int height, int tileWidth, int tileHeight, int stride, long budget, boolean incremental, boolean requestArena) {
        int wireBytes() { return MvsPacketReader.maxPayloadBytes(width, height); }
        long nativeBudget() { return budget - wireBytes() - NativeLosslessReader.RESERVATION_BYTES; }

        long requiredMapping() {
            if (!requestArena) return -1;
            return NativeFrameSession.ArenaSelection.required(width, height, tileWidth, tileHeight, stride, incremental);
        }

        boolean canRequestMapping() {
            // Record the preference in Rust even if this geometry exceeds its current budget.
            return requestArena && NativeFrameSession.ArenaSelection.availableFor(tileWidth, tileHeight, stride);
        }

        long requiredHeap() {
            return NativeFrameSession.requiredBytes(width, height, tileWidth, tileHeight, stride, incremental);
        }

        long reserved(long arenaBytes) {
            long bytes = arenaBytes > 0 ? requiredMapping() : requiredHeap();
            return bytes < 0 ? -1 : bytes + wireBytes() + NativeLosslessReader.RESERVATION_BYTES;
        }

        NativeWireSession.ArenaAdmission admission(long bytes, int status) {
            long required = requiredMapping();
            String reason;
            if (bytes > 0) reason = "MAPPED";
            else if (!requestArena) reason = "NOT_REQUESTED";
            else if (tileWidth != 64 || tileHeight != 32 || stride != 0) reason = "TILE_LAYOUT_OR_OUTPUT";
            else if (!canRequestMapping()) reason = "ARENA_ABI";
            else if (required < 0) reason = "SIZE_OR_OVERFLOW";
            else if (required > nativeBudget()) reason = "PIXEL_BUDGET";
            else reason = driverReason(status);
            return new NativeWireSession.ArenaAdmission(requestArena, reason, width, height, required, nativeBudget(), bytes, status);
        }

        private static String driverReason(int code) {
            return switch (code) {
                case -1 -> "VULKAN_BRIDGE_ABI";
                case 1 -> "VULKAN_GEOMETRY";
                case 2 -> "VULKAN_LOADER";
                case 3 -> "VULKAN_ENTRY";
                case 4 -> "VULKAN_API";
                case 5 -> "WSI_EXTENSION";
                case 6 -> "VULKAN_ENUMERATION";
                case 7 -> "VULKAN_DEVICE_OR_WSI_FEATURE";
                case 8 -> "VULKAN_DRIVER";
                case 9 -> "MAPPED_MEMORY_TYPE_OR_ALIGNMENT";
                case 10 -> "ALLOCATION_OR_STORAGE_LIMIT";
                default -> "ARENA_ADMISSION_UNAVAILABLE";
            };
        }

        boolean fits() {
            long bytes = requiredHeap();
            return bytes > 0 && bytes <= nativeBudget();
        }
    }

    private final NativeFrameSession session;
    private Spec spec;
    private NativeWireMemory memory;

    NativeWireGeometry(NativeFrameSession session, Spec spec) {
        this.session = session;
        this.spec = spec;
        memory = new NativeWireMemory(spec.wireBytes());
    }

    ByteBuffer buffer() { return memory.buffer(); }

    long reservedBytes(long arenaBytes) { return spec.reserved(arenaBytes); }

    NativeWireSession.ArenaAdmission admission() {
        return spec.admission(session.sharedArenaBytes(), NativeFrameSession.ArenaSelection.admission(session));
    }

    void validate(RectangleHeader h) throws DecodeException {
        if (h.x() < 0 || h.y() < 0 || h.width() <= 0 || h.height() <= 0
                || (long) h.x() + h.width() > spec.width() || (long) h.y() + h.height() > spec.height())
            throw new DecodeException(DecodeException.Reason.INVALID_BOUNDS, h.encodingId(), "Native rectangle bounds");
    }

    void resize(long generation, int width, int height, int stride) throws IOException {
        var next = new Spec(width, height, spec.tileWidth(), spec.tileHeight(), stride, spec.budget(),
                spec.incremental(), spec.requestArena());
        if (!next.fits()) throw new IOException("Native geometry exceeds reservation");
        // Free old packet scratch before admitting the next Store, preventing overlap
        // even when the new geometry has a larger packet cap.
        memory.close();
        awaitGeometry(generation, next);
        memory = new NativeWireMemory(next.wireBytes());
        spec = next;
    }

    private void awaitGeometry(long generation, Spec next) throws IOException {
        long start = System.nanoTime();
        while (!session.tryResize(generation, next.width(), next.height(), next.tileWidth(),
                next.tileHeight(), next.stride(), next.nativeBudget())) {
            if (System.nanoTime() - start >= TimeUnit.SECONDS.toNanos(2))
                throw new IOException("Native geometry handoff timed out");
            try {
                TimeUnit.MILLISECONDS.sleep(1);
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                var failure = new InterruptedIOException("Native geometry handoff interrupted");
                failure.initCause(interrupted);
                throw failure;
            }
        }
    }

    @Override public void close() { memory.close(); }
}
