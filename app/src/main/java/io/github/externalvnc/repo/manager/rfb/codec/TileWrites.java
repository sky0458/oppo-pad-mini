package io.github.externalvnc.repo.manager.rfb.codec;

import java.nio.LongBuffer;
import java.util.BitSet;

/** Immutable snapshot of the 8×8 tiles written by one verified rectangle. */
public final class TileWrites {
    @FunctionalInterface public interface RunConsumer {
        void accept(int x, int y, int width, int height);
    }

    private final int x, y, width, height, columns;
    private final BitSet written;

    public TileWrites(int x, int y, int width, int height, long[] scratch) {
        this.x = x;
        this.y = y;
        this.width = width;
        this.height = height;
        columns = (width + 7) / 8;
        int tiles = columns * ((height + 7) / 8);
        written = BitSet.valueOf(LongBuffer.wrap(scratch, 0, (tiles + 63) / 64));
        written.clear(tiles, Math.max(tiles, written.length()));
    }

    public void forEachRun(RunConsumer target) {
        for (int tile = written.nextSetBit(0); tile >= 0; ) {
            int row = tile / columns;
            int left = (tile % columns) * 8;
            int end = Math.min((row + 1) * columns, written.nextClearBit(tile));
            int right = Math.min(width, (end - row * columns) * 8);
            int top = row * 8;
            target.accept(x + left, y + top, right - left, Math.min(8, height - top));
            tile = written.nextSetBit(end);
        }
    }
}
