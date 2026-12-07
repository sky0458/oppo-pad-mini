package io.github.externalvnc.repo.manager.rfb.codec;

import io.github.externalvnc.repo.manager.rfb.FramebufferState;
import io.github.externalvnc.repo.manager.rfb.codec.ard.mvs.MvsPacketReader;
import java.io.DataInputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.util.function.IntPredicate;

/**
 * Alpha.3 wire-to-native candidate. Owns all currently advertised pixel encodings
 * for one fixed geometry; no Java canonical pixels are created. RFB control-plane
 * metadata, geometry changes, and recovery are still integration gates.
 */
public final class NativeWireSession implements AutoCloseable {
    private static final long LIMIT = 160L * 1024 * 1024;
    private final NativeFrameSession session;
    private final NativeWireMemory memory;
    private final NativeLosslessReader lossless;
    private final DecodeContext context;
    private final int width, height;
    private final boolean apple;
    private boolean closed;

    private NativeWireSession(NativeFrameSession session, NativeWireMemory memory, NativeLosslessReader lossless,
                              DecodeContext context, int width, int height, boolean apple) {
        this.session = session;
        this.memory = memory;
        this.lossless = lossless;
        this.context = context;
        this.width = width;
        this.height = height;
        this.apple = apple;
    }

    private static boolean supported(PixelFormat format) {
        return format.isRgb565Le() || format.isRgb888Le();
    }

    private static int wireBytes(int width, int height) {
        return MvsPacketReader.maxPayloadBytes(width, height);
    }

    public static long requiredBytes(int width, int height, int tileWidth, int tileHeight, int outputStride) {
        long store = NativeFrameSession.requiredBytes(width, height, tileWidth, tileHeight, outputStride);
        return store < 0 ? -1 : store + wireBytes(width, height) + NativeLosslessReader.RESERVATION_BYTES;
    }

    public static NativeWireSession open(long logical, long transport, long geometry, int width, int height,
                                         int tileWidth, int tileHeight, int outputStride,
                                         long pixelBudget, long codecBudget, PixelFormat format, boolean apple) {
        if (!supported(format) || !Boolean.parseBoolean(System.getProperty("externalvnc.nativeZlib", "true"))) return null;
        long required = requiredBytes(width, height, tileWidth, tileHeight, outputStride);
        long budget = Math.min(pixelBudget, LIMIT);
        if (required < 0 || required > budget) return null;
        int wire = wireBytes(width, height);
        long remaining = budget - wire - NativeLosslessReader.RESERVATION_BYTES;
        var session = NativeFrameSession.open(logical, transport, geometry, width, height,
                tileWidth, tileHeight, outputStride, remaining, codecBudget);
        if (session == null) return null;
        return allocate(session, width, height, wire, format, apple);
    }

    private static NativeWireSession allocate(NativeFrameSession session, int width, int height, int wire,
                                              PixelFormat format, boolean apple) {
        NativeWireMemory memory = null;
        NativeLosslessReader lossless = null;
        try {
            memory = new NativeWireMemory(wire);
            // Metadata-only context: no resize or Java pixel allocation.
            var context = new DecodeContext(format, new FramebufferState(), System::nanoTime, apple);
            lossless = new NativeLosslessReader(session, context);
            return new NativeWireSession(session, memory, lossless, context, width, height, apple);
        } catch (RuntimeException | LinkageError | OutOfMemoryError failure) {
            try {
                if (lossless != null) lossless.close();
            } finally {
                try { if (memory != null) memory.close(); }
                finally { session.close(); }
            }
            return null;
        }
    }

    /** Reads exactly count pixel rectangles after the control-plane update header.
     * Metadata must be handled by the control plane, not silently consumed as pixels.
     * A malformed/unsupported rectangle retires the whole transaction and its stream state.
     */
    public synchronized long readUpdate(DataInputStream in, int count, IntPredicate advertised) throws IOException {
        if (closed || count < 0 || count > 65535) throw new IOException("Invalid native update");
        session.begin();
        boolean committed = false;
        try {
            for (int i = 0; i < count; i++) {
                RectangleHeader h = new RectangleHeader(in.readUnsignedShort(), in.readUnsignedShort(),
                        in.readUnsignedShort(), in.readUnsignedShort(), in.readInt());
                if (!advertised.test(h.encodingId()))
                    throw new DecodeException(DecodeException.Reason.UNADVERTISED_ENCODING, h.encodingId(), "Unadvertised encoding");
                rectangle(in, h);
            }
            long sequence = session.commitAuto();
            committed = true;
            return sequence;
        } finally {
            if (!committed) session.abort();
        }
    }

    private void rectangle(DataInputStream in, RectangleHeader h) throws IOException {
        ByteBuffer wire = memory.buffer();
        if (h.encodingId() == EncodingId.ARD_MVS && apple) {
            mvs(in, h, wire);
            return;
        }
        validate(h);
        switch (h.encodingId()) {
            case EncodingId.RAW -> lossless.raw(in, h, wire);
            case EncodingId.ZLIB -> lossless.compressed(in, h, false);
            case EncodingId.ZRLE -> lossless.zrle(in, h, wire);
            case EncodingId.COPY_RECT -> session.copyRect(in.readUnsignedShort(), in.readUnsignedShort(),
                    h.x(), h.y(), h.width(), h.height());
            case EncodingId.ARD_THOUSANDS -> {
                if (!apple) throw unsupported(h);
                lossless.compressed(in, h, true);
            }
            default -> throw unsupported(h);
        }
    }

    private void mvs(DataInputStream in, RectangleHeader h, ByteBuffer wire) throws IOException {
        long length = Integer.toUnsignedLong(in.readInt());
        if (length < 1 || length > MvsPacketReader.maxPayloadBytes(h.width(), h.height())
                || length > wire.capacity())
            throw new DecodeException(DecodeException.Reason.INVALID_LENGTH, h.encodingId(), "Invalid MVS payload");
        NativeLosslessReader.readDirect(in, wire, (int) length, context.compressedChunk());
        if ((wire.get(0) & 255) != MvsPacketReader.UPDATE_QUANTIZATION) validate(h);
        session.mvs(h.x(), h.y(), h.width(), h.height(), wire, (int) length);
    }

    private void validate(RectangleHeader h) throws DecodeException {
        if (h.width() <= 0 || h.height() <= 0 || (long) h.x() + h.width() > width
                || (long) h.y() + h.height() > height)
            throw new DecodeException(DecodeException.Reason.INVALID_BOUNDS, h.encodingId(), "Native rectangle bounds");
    }

    private static DecodeException unsupported(RectangleHeader h) {
        return new DecodeException(DecodeException.Reason.UNKNOWN_ENCODING, h.encodingId(), "Unsupported native pixel encoding");
    }

    public NativeFrameSession.Lease acquire(long outputGeneration) {
        return session.acquire(outputGeneration);
    }

    @Override public synchronized void close() {
        if (closed) return;
        closed = true;
        try { lossless.close(); }
        finally {
            try { memory.close(); }
            finally { session.close(); }
        }
    }
}
