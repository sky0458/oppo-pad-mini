package io.github.externalvnc.repo.manager.rfb.codec;

import io.github.externalvnc.repo.manager.rfb.FramebufferState;
import java.io.DataInputStream;
import java.io.IOException;
import java.util.zip.DataFormatException;
import java.util.zip.Inflater;
import java.util.function.LongPredicate;

/**
 * Decodes RFB Zlib rectangles (encoding 6) using a dedicated persistent Inflater for one transport
 * and bounded streaming buffers from DecodeContext (zero full-rectangle byte[] allocations).
 * Inflater is never shared with ZRLE, ARD Thousands, or other connections.
 */
public final class ZlibDecoder implements RectangleDecoder {
    private static final long MAX_COMPRESSED_OVERHEAD = 65536L;
    private static final int OUTPUT_STRIP_BYTES = 256 * 1024;
    private final ZlibRowDamage damage = new ZlibRowDamage();
    private final LongPredicate reserveNative;

    private ZlibInflateAccess inflater;
    private String reportedBackend = "JAVA";
    private boolean closed;

    public ZlibDecoder() { this(bytes -> true); }

    public ZlibDecoder(LongPredicate reserveNative) { this.reserveNative = reserveNative; }

    @Override public int encodingId() { return EncodingId.ZLIB; }

    @Override public DecodeResult decode(DataInputStream in, RectangleHeader header, DecodeContext context)
            throws IOException {
        if (closed) throw new IllegalStateException("ZlibDecoder is closed");
        context.validateBounds(header);
        long expandedLong = expandedSize(header, context.pixelFormat());
        long startNs = context.nowNanos();
        int compressedLength = in.readInt();
        long headerReadNs = Math.max(0L, context.nowNanos() - startNs);
        validateCompressedLength(compressedLength, expandedLong + MAX_COMPRESSED_OVERHEAD);
        if (inflater == null) inflater = createInflater(context.pixelFormat());
        var stream = new ZlibChunkedReader(in, inflater, context, EncodingId.ZLIB,
                compressedLength, header.width(), header.height());
        inflateRows(stream, header, context);
        long doneNs = context.nowNanos();
        long readNs = headerReadNs + stream.readNs();
        long decodeNs = Math.max(0L, (doneNs - startNs) - readNs);
        context.framebuffer().markValid(header.x(), header.y(), header.width(), header.height());
        return result(header, compressedLength, readNs, decodeNs, expandedLong);
    }

    private ZlibInflateAccess createInflater(PixelFormat format) {
        if (NativePixelBridge.available() && reserveNative.test(NativePixelBridge.RESERVATION_BYTES)) {
            damage.nativePixels().prepare();
        }
        var nativeStream = NativeZlibInflater.create(damage.nativePixels(), format);
        return nativeStream != null ? nativeStream : new ZlibInflateAccess.Java(new Inflater());
    }

    private static long expandedSize(RectangleHeader header, PixelFormat format) throws DecodeException {
        int w = header.width(), h = header.height();
        long expandedLong = (long) w * h * format.bytesPerPixel();
        long maxCompressed = expandedLong + MAX_COMPRESSED_OVERHEAD;
        if (expandedLong <= 0 || expandedLong > (long) FramebufferState.MAX_PIXELS * 4L
                || maxCompressed > Integer.MAX_VALUE) {
            throw new DecodeException(DecodeException.Reason.INVALID_LENGTH, EncodingId.ZLIB,
                    "Zlib rectangle size overflow " + w + "x" + h);
        }
        return expandedLong;
    }

    private static void validateCompressedLength(int compressedLength, long maxCompressed) throws DecodeException {
        if (compressedLength < 1 || compressedLength > maxCompressed) {
            throw new DecodeException(DecodeException.Reason.INVALID_LENGTH, EncodingId.ZLIB,
                    "Invalid zlib rectangle size=" + compressedLength);
        }
    }

    /** Inflate bounded strips and update pixels before verifying the persistent stream boundary. */
    private void inflateRows(ZlibChunkedReader stream, RectangleHeader header, DecodeContext context)
            throws IOException {
        PixelFormat format = context.pixelFormat();
        FramebufferState framebuffer = context.framebuffer();
        int x = header.x(), y = header.y(), w = header.width(), h = header.height();
        int stride = format.bytesPerPixel();
        int rowStride = w * stride;
        int rowsPerStrip = Math.max(1, Math.min(h, OUTPUT_STRIP_BYTES / rowStride));
        int stripBytes = rowsPerStrip * rowStride;
        byte[] strip = stripBuffer(context, w, rowsPerStrip, stripBytes, format);
        int[] pixels = framebuffer.pixels();
        int fbWidth = framebuffer.width();
        damage.begin(w, h, framebuffer.isComplete());
        try {
            for (int row = 0; row < h; row += rowsPerStrip) {
                int count = Math.min(rowsPerStrip, h - row);
                stream.inflateFully(strip, count * rowStride);
                damage.writeStrip(strip, pixels, (y + row) * fbWidth + x, fbWidth, row, count, format);
            }
            stream.finishAndVerifyBoundary();
        } catch (DataFormatException error) {
            throw new DecodeException(DecodeException.Reason.CORRUPT_STREAM, EncodingId.ZLIB,
                    "Invalid VNC zlib compressed frame", error);
        }

    }

    private byte[] stripBuffer(DecodeContext context, int width, int rows, int bytes, PixelFormat format) {
        if (inflater instanceof NativeZlibInflater && damage.nativePixels().supports(width, rows, format)) return null;
        return context.stripBuffer(bytes > DecodeContext.STREAM_CHUNK_BYTES ? Math.max(OUTPUT_STRIP_BYTES, bytes) : bytes);
    }

    private DecodeResult result(RectangleHeader header, int compressedLength, long readNs,
                                long decodeNs, long expandedLong) {
        int x = header.x(), y = header.y(), w = header.width(), h = header.height();
        var changed = damage.bounds(x, y);
        if (changed != null) {
            return DecodeResult.partialPixelUpdate(EncodingId.ZLIB, x, y, w, h, 4L + compressedLength,
                    readNs, decodeNs, expandedLong, (long) changed.width() * changed.height(),
                    java.util.Collections.singletonList(changed), 0, 0);
        }
        return new DecodeResult(EncodingId.ZLIB, x, y, w, h, 4L + compressedLength,
                readNs, decodeNs, expandedLong);
    }

    /** Reports an actually executed native kernel, not simply a loaded library. */
    public String pixelBackend() {
        String pixels = damage.backend();
        return inflater instanceof NativeZlibInflater ? "NATIVE_ZLIB_" + pixels.replace("NATIVE_", "") : pixels;
    }

    public String takeBackendNotice() {
        String actual = pixelBackend();
        if (actual.equals(reportedBackend)) return null;
        reportedBackend = actual;
        return actual;
    }

    @Override public void close() {
        if (closed) return;
        closed = true;
        try {
            if (inflater != null) inflater.close();
        } finally {
            inflater = null;
            damage.release();
        }
    }
}
