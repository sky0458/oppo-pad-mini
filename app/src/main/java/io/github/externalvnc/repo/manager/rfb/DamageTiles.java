package io.github.externalvnc.repo.manager.rfb;

import io.github.externalvnc.repo.manager.rfb.codec.DecodeResult;
import java.util.BitSet;

/** Union of the pixels written since the last capture. Two reusable maps separate pending and leased damage. */
final class DamageTiles {
    private final int width;
    private final BitSet written;
    private final BitSet rowBoundaries;
    private int count;

    record Rect(int x, int y, int width, int height) {
        int pixels() { return width * height; }
    }

    DamageTiles(int width, int height) {
        this.width = width;
        written = new BitSet(width * height);
        rowBoundaries = new BitSet(height + 1);
    }

    void mark(DecodeResult result) {
        if (result.tileWrites() != null) {
            result.tileWrites().forEachRun(this::mark);
        } else if (result.dirtyRects().isEmpty()) {
            mark(result.x(), result.y(), result.width(), result.height());
        } else {
            for (var rect : result.dirtyRects()) mark(rect.x(), rect.y(), rect.width(), rect.height());
        }
    }

    void mark(int x, int y, int w, int h) {
        if (w <= 0 || h <= 0) return;
        count = -1;
        rowBoundaries.set(y);
        rowBoundaries.set(y + h);
        if (w == width) {
            written.set(y * width, (y + h) * width);
            return;
        }
        for (int row = y; row < y + h; row++) {
            int start = row * width + x;
            written.set(start, start + w);
        }
    }

    int pixels() {
        if (count < 0) count = written.cardinality();
        return count;
    }

    void merge(DamageTiles other) {
        written.or(other.written);
        rowBoundaries.or(other.rowBoundaries);
        count = -1;
    }

    int next(int start) { return written.nextSetBit(start); }

    /** All marked rectangles have constant horizontal coverage up to the next row boundary. */
    int bandEnd(int y) { return rowBoundaries.nextSetBit(y + 1); }

    int endOfRun(int start, int rowEnd) { return Math.min(rowEnd, written.nextClearBit(start)); }

    boolean matchesRun(int start, int end, int rowStart, int rowEnd) {
        return written.get(start) && (start == rowStart || !written.get(start - 1))
                && endOfRun(start, rowEnd) == end;
    }

    boolean empty() { return written.isEmpty(); }

    void clear() {
        written.clear();
        rowBoundaries.clear();
        count = 0;
    }
}
