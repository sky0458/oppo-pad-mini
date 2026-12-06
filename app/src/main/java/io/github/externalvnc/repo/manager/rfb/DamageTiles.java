package io.github.externalvnc.repo.manager.rfb;

import java.util.BitSet;

/** Union of the pixels written since the last capture. Two reusable maps separate pending and leased damage. */
final class DamageTiles {
    private final int width;
    private final BitSet written;
    private int count;

    record Rect(int x, int y, int width, int height) {
        int pixels() { return width * height; }
    }

    DamageTiles(int width, int height) {
        this.width = width;
        written = new BitSet(width * height);
    }

    void mark(int x, int y, int w, int h) {
        if (w <= 0 || h <= 0) return;
        count = -1;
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
        count = -1;
    }

    int next(int start) { return written.nextSetBit(start); }

    int endOfRun(int start, int rowEnd) { return Math.min(rowEnd, written.nextClearBit(start)); }

    boolean matchesRun(int start, int end, int rowStart, int rowEnd) {
        return written.get(start) && (start == rowStart || !written.get(start - 1))
                && endOfRun(start, rowEnd) == end;
    }

    boolean empty() { return written.isEmpty(); }

    void clear() {
        written.clear();
        count = 0;
    }
}
