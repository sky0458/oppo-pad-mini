package io.github.externalvnc.repo.manager.rfb.codec;

import java.io.DataInputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.util.zip.DataFormatException;

/** Reader-owned lossless streams, each persistent stream has independent history. */
final class NativeLosslessReader implements AutoCloseable {
    static final int STRIP_BYTES = 256 * 1024;
    // One shared kernel scratch, two zlib states/allocator caps, Java context and ZRLE scratch.
    static final long RESERVATION_BYTES = NativePixelBridge.RESERVATION_BYTES + 320L * 1024 + 256L * 1024;
    private final NativeFrameSession session;
    private final DecodeContext context;
    private final NativePixelBridge scratch = new NativePixelBridge();
    private final ZrleDecoder zrle = new ZrleDecoder();
    private NativeZlibInflater zlib;
    private NativeZlibInflater thousands;

    NativeLosslessReader(NativeFrameSession session, DecodeContext context) {
        this.session = session;
        this.context = context;
        if (!scratch.prepare()) throw new IllegalStateException("Native inflate scratch unavailable");
    }

    void raw(DataInputStream in, RectangleHeader h, ByteBuffer wire) throws IOException {
        int stride = context.pixelFormat().bytesPerPixel();
        int rowBytes = h.width() * stride;
        int rows = Math.max(1, STRIP_BYTES / rowBytes);
        long total = (long) rowBytes * h.height();
        context.progress().onRectangleStart(h.encodingId(), h.width(), h.height(), total, context.nowNanos());
        for (int y = 0; y < h.height(); y += rows) {
            int n = Math.min(rows, h.height() - y);
            int bytes = n * rowBytes;
            readDirect(in, wire, bytes, context.compressedChunk());
            context.progress().onPayloadConsumed((long) (y + n) * rowBytes, context.nowNanos());
            session.raw(h.x(), h.y() + y, h.width(), n, stride, wire, bytes);
            context.progress().onDecodeProgress((long) (y + n) * rowBytes, (long) (y + n) * h.width(), context.nowNanos());
        }
        context.progress().onPayloadCompleted(context.nowNanos());
    }

    private NativeZlibInflater stream(boolean apple) {
        if (apple) {
            if (thousands == null) thousands = NativeZlibInflater.create(scratch, PixelFormat.RGB565_LE);
            return thousands;
        }
        if (zlib == null) zlib = NativeZlibInflater.create(scratch, context.pixelFormat());
        return zlib;
    }

    void compressed(DataInputStream in, RectangleHeader h, boolean apple) throws IOException {
        int stride = apple ? 2 : context.pixelFormat().bytesPerPixel();
        long expanded = (long) h.width() * h.height() * stride;
        long length = Integer.toUnsignedLong(in.readInt());
        if (length < 1 || length > expanded + 65536L)
            throw new DecodeException(DecodeException.Reason.INVALID_LENGTH, h.encodingId(), "Invalid compressed length");
        NativeZlibInflater inflater = stream(apple);
        if (inflater == null) throw new IOException("Native persistent inflater unavailable");
        var reader = new ZlibChunkedReader(in, inflater, context, h.encodingId(), length, h.width(), h.height());
        int rowBytes = h.width() * stride;
        int rows = Math.max(1, STRIP_BYTES / rowBytes);
        try {
            for (int y = 0; y < h.height(); y += rows) {
                int n = Math.min(rows, h.height() - y);
                int bytes = n * rowBytes;
                reader.inflateFully(null, bytes);
                // Inflate output remains in the same Native buffer; no decompressed Java array.
                session.raw(h.x(), h.y() + y, h.width(), n, apple ? 5 : stride, scratch.scratch(), bytes);
            }
            reader.finishAndVerifyBoundary();
        } catch (DataFormatException error) {
            throw new DecodeException(DecodeException.Reason.CORRUPT_STREAM, h.encodingId(), "Invalid compressed stream", error);
        }
    }

    void zrle(DataInputStream in, RectangleHeader h, ByteBuffer wire) throws IOException {
        var band = new NativeZrleBand(session, wire, h);
        zrle.decodeTo(in, h, context, band);
        band.verifyComplete();
    }

    static void readDirect(DataInputStream in, ByteBuffer target, int bytes, byte[] chunk) throws IOException {
        target.clear();
        int remaining = bytes;
        while (remaining > 0) {
            int n = Math.min(remaining, chunk.length);
            in.readFully(chunk, 0, n);
            target.put(chunk, 0, n);
            remaining -= n;
        }
    }

    /** Framed MVS payload progress, reported once per bounded socket chunk. */
    static void readDirect(DataInputStream in, ByteBuffer target, int bytes, DecodeContext context) throws IOException {
        target.clear();
        byte[] chunk = context.compressedChunk();
        int consumed = 0;
        while (consumed < bytes) {
            int n = Math.min(bytes - consumed, chunk.length);
            in.readFully(chunk, 0, n);
            target.put(chunk, 0, n);
            consumed += n;
            context.progress().onPayloadConsumed(consumed, context.nowNanos());
        }
    }

    @Override public void close() {
        try {
            if (zlib != null) zlib.close();
        } finally {
            try {
                if (thousands != null) thousands.close();
            } finally {
                try { zrle.close(); }
                finally { scratch.close(); }
            }
        }
    }
}
