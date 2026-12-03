package io.github.externalvnc.repo.manager.rfb.codec;

import io.github.externalvnc.repo.manager.rfb.FramebufferState;
import java.io.DataInputStream;
import java.io.IOException;

/** Decodes RFB Raw rectangles (encoding 0) row by row with reusable line scratch memory. */
public final class RawDecoder implements RectangleDecoder {
    private byte[] lineBuffer = new byte[0];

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
        if (lineBuffer.length < rowBytes) {
            lineBuffer = new byte[rowBytes];
        }
        int[] pixels = framebuffer.pixels();
        int fbWidth = framebuffer.width();
        long startNs = context.nowNanos();
        long readNs = 0;
        for (int row = 0; row < h; row++) {
            long r0 = context.nowNanos();
            in.readFully(lineBuffer, 0, rowBytes);
            readNs += context.nowNanos() - r0;
            PixelReader.decodeRow(lineBuffer, 0, pixels, (y + row) * fbWidth + x, w, format);
        }
        long decodeNs = Math.max(0L, context.nowNanos() - startNs - readNs);
        framebuffer.markValid(x, y, w, h);
        return new DecodeResult(EncodingId.RAW, x, y, w, h, totalBytes, readNs, decodeNs, totalBytes);
    }

    @Override public void close() {
        lineBuffer = new byte[0];
    }
}
