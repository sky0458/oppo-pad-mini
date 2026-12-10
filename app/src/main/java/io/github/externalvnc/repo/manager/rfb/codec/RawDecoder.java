package io.github.externalvnc.repo.manager.rfb.codec;

import io.github.externalvnc.repo.manager.rfb.FramebufferState;
import java.io.DataInputStream;
import java.io.IOException;

/** Decodes RFB Raw rectangles (encoding 0) row by row using DecodeContext's reusable row scratch. */
public final class RawDecoder implements RectangleDecoder {
    @Override public int encodingId() { return EncodingId.RAW; }

    @Override public DecodeResult decode(DataInputStream in, RectangleHeader header, DecodeContext context)
            throws IOException {
        context.validateBounds(header);
        PixelFormat format = context.pixelFormat();
        FramebufferState framebuffer = context.framebuffer();
        int x = header.x(), y = header.y(), w = header.width(), h = header.height();
        int stride = format.bytesPerPixel();
        long rowBytesLong = (long) w * stride;
        long totalBytes = rowBytesLong * h;
        if (rowBytesLong > Integer.MAX_VALUE || totalBytes > (long) FramebufferState.MAX_PIXELS * 4L) {
            throw new DecodeException(DecodeException.Reason.INVALID_LENGTH, EncodingId.RAW,
                    "Raw rectangle size overflow " + w + "x" + h);
        }
        int rowBytes = (int) rowBytesLong;
        byte[] lineBuffer = context.stripBuffer(rowBytes);
        int[] pixels = framebuffer.pixels();
        int fbWidth = framebuffer.width();
        DecodeProgressObserver progress = context.progress();
        long startNs = context.nowNanos();
        progress.onRectangleStart(EncodingId.RAW, w, h, totalBytes, startNs);
        long readNs = 0;
        long consumed = 0;
        long nextReport = DecodeContext.STREAM_CHUNK_BYTES;
        for (int row = 0; row < h; row++) {
            long r0 = context.nowNanos();
            in.readFully(lineBuffer, 0, rowBytes);
            long r1 = context.nowNanos();
            readNs += Math.max(0L, r1 - r0);
            consumed += rowBytes;
            PixelReader.decodeRow(lineBuffer, 0, pixels, (y + row) * fbWidth + x, w, format);
            if (consumed >= nextReport || row == h - 1) {
                long now = context.nowNanos();
                progress.onPayloadConsumed(consumed, now);
                progress.onDecodeProgress(consumed, (long) (row + 1) * w, now);
                nextReport = consumed + DecodeContext.STREAM_CHUNK_BYTES;
            }
        }
        long decodeNs = Math.max(0L, context.nowNanos() - startNs - readNs);
        framebuffer.markValid(x, y, w, h);
        return new DecodeResult(EncodingId.RAW, x, y, w, h, totalBytes, readNs, decodeNs, totalBytes);
    }

    @Override public void close() { }
}
