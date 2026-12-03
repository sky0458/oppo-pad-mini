package io.github.externalvnc.repo.manager.rfb.codec;

import io.github.externalvnc.repo.manager.rfb.FramebufferState;
import java.io.DataInputStream;
import java.io.IOException;

/** Decodes RFB CopyRect rectangles (encoding 1), preserving overlap safety and pixel coverage. */
public final class CopyRectDecoder implements RectangleDecoder {
    @Override public int encodingId() { return EncodingId.COPY_RECT; }

    @Override public DecodeResult decode(DataInputStream in, RectangleHeader header, DecodeContext context)
            throws IOException {
        context.validateBounds(header);
        long startNs = context.nowNanos();
        int sourceX = in.readUnsignedShort();
        int sourceY = in.readUnsignedShort();
        long readDoneNs = context.nowNanos();
        FramebufferState framebuffer = context.framebuffer();
        framebuffer.copyRect(sourceX, sourceY, header.x(), header.y(), header.width(), header.height());
        long doneNs = context.nowNanos();
        return new DecodeResult(EncodingId.COPY_RECT, header.x(), header.y(), header.width(), header.height(),
                4L, Math.max(0L, readDoneNs - startNs), Math.max(0L, doneNs - readDoneNs), 0L);
    }
}
