package io.github.externalvnc.repo.manager.rfb.codec;

import io.github.externalvnc.repo.manager.rfb.codec.ard.mvs.MvsPacketReader;
import java.io.IOException;
import java.io.InterruptedIOException;
import java.nio.ByteBuffer;
import java.util.concurrent.TimeUnit;

/** Reader-owned geometry and wire reservation, separate from persistent decoder streams. */
final class NativeWireGeometry implements AutoCloseable {
    record Spec(int width, int height, int tileWidth, int tileHeight, int stride, long budget, boolean incremental, boolean preferArena) {
        int wireBytes() { return MvsPacketReader.maxPayloadBytes(width, height); }
        long nativeBudget() { return budget - wireBytes() - NativeLosslessReader.RESERVATION_BYTES; }

        long required() {
            if (preferArena) {
                long shared = arenaRequired();
                if (shared > 0 && shared <= nativeBudget()) return shared;
            }
            return NativeFrameSession.requiredBytes(width, height, tileWidth, tileHeight, stride, incremental);
        }

        private long arenaRequired() {
            return NativeFrameSession.ArenaSelection.required(width, height, tileWidth, tileHeight, stride, incremental);
        }

        Spec selectArena(boolean requested) {
            if (!requested) return this;
            long shared = arenaRequired();
            return shared > 0 && shared <= nativeBudget()
                    ? new Spec(width, height, tileWidth, tileHeight, stride, budget, incremental, true) : this;
        }

        boolean fits() {
            long bytes = required();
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

    long reservedBytes() {
        long required = spec.required();
        return required < 0 ? -1 : required + spec.wireBytes() + NativeLosslessReader.RESERVATION_BYTES;
    }

    void validate(RectangleHeader h) throws DecodeException {
        if (h.x() < 0 || h.y() < 0 || h.width() <= 0 || h.height() <= 0
                || (long) h.x() + h.width() > spec.width() || (long) h.y() + h.height() > spec.height())
            throw new DecodeException(DecodeException.Reason.INVALID_BOUNDS, h.encodingId(), "Native rectangle bounds");
    }

    void resize(long generation, int width, int height, int stride) throws IOException {
        var next = new Spec(width, height, spec.tileWidth(), spec.tileHeight(), stride, spec.budget(),
                spec.incremental(), spec.preferArena());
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
