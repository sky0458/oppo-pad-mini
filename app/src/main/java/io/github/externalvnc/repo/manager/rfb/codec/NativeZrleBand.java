package io.github.externalvnc.repo.manager.rfb.codec;

import java.nio.IntBuffer;
import java.nio.ByteBuffer;

/** Batches horizontally adjacent ZRLE tiles into at most 256 KiB per JNI write. */
final class NativeZrleBand implements ZrleDecoder.TileSink {
    private static final int MAX_WIDTH = 1024;
    private final NativeFrameSession session;
    private final ByteBuffer memory;
    private final IntBuffer pixels;
    private final int right;
    private int x, y, width, height, filled;

    NativeZrleBand(NativeFrameSession session, ByteBuffer memory, RectangleHeader rect) {
        this.session = session;
        this.memory = memory;
        memory.clear();
        pixels = memory.asIntBuffer();
        right = rect.x() + rect.width();
    }

    @Override public void write(int tx, int ty, int tw, int th, int[] tile) {
        if (filled == 0) {
            x = tx;
            y = ty;
            width = Math.min(MAX_WIDTH, right - tx);
            height = th;
        }
        if (tx != x + filled || ty != y || th != height || filled + tw > width)
            throw new IllegalStateException("ZRLE tile order");
        for (int row = 0; row < th; row++) {
            pixels.position(row * width + filled);
            pixels.put(tile, row * tw, tw);
        }
        filled += tw;
        if (filled == width) {
            // ARGB ints are packed B,G,R,A in little-endian scratch; opaque alpha is preserved.
            session.raw(x, y, width, height, 4, memory, width * height * 4);
            filled = 0;
        }
    }

    void verifyComplete() {
        if (filled != 0) throw new IllegalStateException("Incomplete ZRLE band");
    }
}
