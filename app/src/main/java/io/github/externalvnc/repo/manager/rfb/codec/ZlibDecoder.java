package io.github.externalvnc.repo.manager.rfb.codec;

import io.github.externalvnc.repo.manager.rfb.FramebufferState;
import java.io.DataInputStream;
import java.io.IOException;
import java.util.zip.DataFormatException;
import java.util.zip.Inflater;

/**
 * Decodes RFB Zlib rectangles (encoding 6) using a dedicated persistent Inflater for one transport.
 * Never shared with ZRLE, ARD Thousands, or other connections.
 */
public final class ZlibDecoder implements RectangleDecoder {
    private static final long MAX_COMPRESSED_OVERHEAD = 65536L;

    private Inflater inflater;
    private byte[] compressedScratch = new byte[0];
    private byte[] decodedScratch = new byte[0];
    private final byte[] flushScratch = new byte[32];
    private boolean closed;

    @Override public int encodingId() { return EncodingId.ZLIB; }

    @Override public DecodeResult decode(DataInputStream in, RectangleHeader header, DecodeContext context)
            throws IOException {
        if (closed) throw new IllegalStateException("ZlibDecoder is closed");
        context.validateBounds(header);
        PixelFormat format = context.pixelFormat();
        FramebufferState framebuffer = context.framebuffer();
        int x = header.x(), y = header.y(), w = header.width(), h = header.height();
        int stride = format.bytesPerPixel();
        long expandedLong = (long) w * h * stride;
        long maxCompressed = expandedLong + MAX_COMPRESSED_OVERHEAD;
        if (expandedLong <= 0 || expandedLong > (long) FramebufferState.MAX_PIXELS * 4L
                || maxCompressed > Integer.MAX_VALUE) {
            throw new DecodeException(DecodeException.Reason.INVALID_LENGTH, EncodingId.ZLIB,
                    "Zlib rectangle size overflow " + w + "x" + h);
        }

        long startNs = context.nowNanos();
        int compressedLength = in.readInt();
        if (compressedLength < 1 || compressedLength > maxCompressed) {
            throw new DecodeException(DecodeException.Reason.INVALID_LENGTH, EncodingId.ZLIB,
                    "Invalid zlib rectangle size=" + compressedLength);
        }
        if (compressedScratch.length < compressedLength) {
            compressedScratch = new byte[compressedLength];
        }
        in.readFully(compressedScratch, 0, compressedLength);
        long readDoneNs = context.nowNanos();

        int expandedLength = (int) expandedLong;
        if (decodedScratch.length < expandedLength) {
            decodedScratch = new byte[expandedLength];
        }
        if (inflater == null) {
            inflater = new Inflater();
        }
        if (!inflater.needsInput()) {
            throw new DecodeException(DecodeException.Reason.CORRUPT_STREAM, EncodingId.ZLIB,
                    "Previous zlib rectangle has trailing compressed input");
        }
        inflater.setInput(compressedScratch, 0, compressedLength);
        int length = 0;
        try {
            while (length < expandedLength) {
                int count = inflater.inflate(decodedScratch, length, expandedLength - length);
                if (count == 0) {
                    throw new DecodeException(DecodeException.Reason.TRUNCATED_STREAM, EncodingId.ZLIB,
                            "Truncated or invalid VNC zlib rectangle");
                }
                length += count;
            }
            // Consume the SYNC_FLUSH marker of this persistent compression stream.
            while (!inflater.needsInput()) {
                int before = inflater.getRemaining();
                int count = inflater.inflate(flushScratch);
                if (count != 0) {
                    throw new DecodeException(DecodeException.Reason.INVALID_DATA, EncodingId.ZLIB,
                            "Extra decompressed zlib pixels");
                }
                if (!inflater.needsInput() && before == inflater.getRemaining()) {
                    throw new DecodeException(DecodeException.Reason.CORRUPT_STREAM, EncodingId.ZLIB,
                            "Invalid zlib stream boundary");
                }
            }
        } catch (DataFormatException error) {
            throw new DecodeException(DecodeException.Reason.CORRUPT_STREAM, EncodingId.ZLIB,
                    "Invalid VNC zlib compressed frame", error);
        }

        int[] pixels = framebuffer.pixels();
        int fbWidth = framebuffer.width();
        int rowStride = w * stride;
        for (int row = 0; row < h; row++) {
            PixelReader.decodeRow(decodedScratch, row * rowStride, pixels, (y + row) * fbWidth + x, w, format);
        }
        long doneNs = context.nowNanos();
        framebuffer.markValid(x, y, w, h);
        return new DecodeResult(EncodingId.ZLIB, x, y, w, h, 4L + compressedLength,
                Math.max(0L, readDoneNs - startNs), Math.max(0L, doneNs - readDoneNs), expandedLong);
    }

    @Override public void close() {
        if (closed) return;
        closed = true;
        if (inflater != null) {
            inflater.end();
            inflater = null;
        }
        compressedScratch = new byte[0];
        decodedScratch = new byte[0];
    }
}
