package io.github.externalvnc.repo.manager.rfb.codec;

import io.github.externalvnc.repo.manager.rfb.codec.ard.mvs.MvsPacketReader;
import java.io.IOException;
import java.io.InterruptedIOException;
import java.nio.ByteBuffer;
import java.util.concurrent.TimeUnit;

/** Reader-owned geometry and wire reservation, separate from persistent decoder streams. */
final class NativeWireGeometry implements AutoCloseable {
    record Spec(int width, int height, int tileWidth, int tileHeight, int stride, long budget, boolean incremental) {
        int wireBytes() { return MvsPacketReader.maxPayloadBytes(width, height); }
        long nativeBudget() { return budget - wireBytes() - NativeLosslessReader.RESERVATION_BYTES; }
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
        return NativeWireSession.requiredBytes(spec.width(), spec.height(), spec.tileWidth(), spec.tileHeight(),
                spec.stride(), spec.incremental());
    }

    void validate(RectangleHeader h) throws DecodeException {
        if (h.x() < 0 || h.y() < 0 || h.width() <= 0 || h.height() <= 0
                || (long) h.x() + h.width() > spec.width() || (long) h.y() + h.height() > spec.height())
            throw new DecodeException(DecodeException.Reason.INVALID_BOUNDS, h.encodingId(), "Native rectangle bounds");
    }

    void resize(long generation, int width, int height, int stride) throws IOException {
        var next = new Spec(width, height, spec.tileWidth(), spec.tileHeight(), stride, spec.budget(), spec.incremental());
        long required = NativeFrameSession.requiredBytes(width, height, next.tileWidth(), next.tileHeight(), stride, next.incremental());
        if (required < 0 || required > next.nativeBudget()) throw new IOException("Native geometry exceeds reservation");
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
