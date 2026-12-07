package io.github.externalvnc.repo.manager.rfb;

import io.github.externalvnc.repo.manager.rfb.codec.DecodeResult;
import java.util.BitSet;
import java.util.List;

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

    /** Checks full run coverage, allowing adjacent patches to cover a single write. */
    boolean coveredBy(List<Rect> patches) {
        var budget = new CoverageBudget(patches);
        for (int start = next(0); start >= 0; ) {
            int y = start / width;
            int rowStart = y * width, rowEnd = rowStart + width;
            int bottom = bandEnd(y);
            while (start >= 0 && start < rowEnd) {
                int end = endOfRun(start, rowEnd);
                bottom = budget.coverRun(start - rowStart, end - rowStart, y, bottom);
                if (bottom < 0) return false;
                start = next(end);
            }
            start = next(bottom * width);
        }
        return true;
    }

    private static final class CoverageBudget {
        private int checksLeft = 8192;
        private final List<Rect> patches;

        CoverageBudget(List<Rect> patches) { this.patches = patches; }

        int coverRun(int x, int end, int y, int bottom) {
            while (x < end) {
                Rect covering = find(x, y);
                if (covering == null) return -1;
                x = covering.x() + covering.width();
                bottom = Math.min(bottom, covering.y() + covering.height());
            }
            return bottom;
        }

        private Rect find(int x, int y) {
            for (Rect patch : patches) {
                if (--checksLeft < 0) return null;
                if (contains(patch, x, y)) return patch;
            }
            return null;
        }
    }

    private static boolean contains(Rect rect, int x, int y) {
        return x >= rect.x() && x < rect.x() + rect.width() && y >= rect.y() && y < rect.y() + rect.height();
    }

    /** A bounded scan of constant-coverage row bands; null requests the normal replan path. */
    Rect bounds(int maxBands) {
        int left = width, right = 0, top = -1, bottom = 0;
        for (int start = next(0); start >= 0; ) {
            if (maxBands-- == 0) return null;
            int y = start / width;
            if (top < 0) top = y;
            left = Math.min(left, start % width);
            right = Math.max(right, written.previousSetBit((y + 1) * width - 1) % width + 1);
            bottom = bandEnd(y);
            start = next(bottom * width);
        }
        return top < 0 ? null : new Rect(left, top, right - left, bottom - top);
    }

    boolean empty() { return written.isEmpty(); }

    void clear() {
        written.clear();
        rowBoundaries.clear();
        count = 0;
    }
}
