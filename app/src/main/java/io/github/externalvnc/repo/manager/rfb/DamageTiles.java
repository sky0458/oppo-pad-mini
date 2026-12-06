package io.github.externalvnc.repo.manager.rfb;

import java.util.BitSet;

/** Bounded bounds per touched tile. One packed value records the exact union inside that tile. */
final class DamageTiles {
    static final int SIZE = 32;
    private static final int MASK = 63;
    private final int columns;
    private final int rows;
    private final int width;
    private final BitSet touched;
    private final BitSet written;
    private final int[] bounds;
    private int pixels;

    record Rect(int x, int y, int width, int height) {
        int pixels() { return width * height; }

        boolean touchesRight(Rect next) {
            return y == next.y && height == next.height && x + width == next.x;
        }

        boolean touchesBelow(Rect next) {
            return x == next.x && width == next.width && y + height == next.y;
        }

        Rect joinRight(Rect next) { return new Rect(x, y, width + next.width, height); }
        Rect joinBelow(Rect next) { return new Rect(x, y, width, height + next.height); }
    }

    DamageTiles(int width, int height) {
        this.width = width;
        columns = (width + SIZE - 1) / SIZE;
        rows = (height + SIZE - 1) / SIZE;
        int count = columns * rows;
        touched = new BitSet(count);
        written = new BitSet(width * height);
        bounds = new int[count];
    }

    void mark(int x, int y, int width, int height) {
        if (width <= 0 || height <= 0) return;
        markBounds(x, y, width, height);
        markWritten(x, y, width, height);
    }

    void markWritten(int x, int y, int w, int h) {
        if (w == width) {
            written.set(y * width, (y + h) * width);
        } else {
            for (int line = y; line < y + h; line++) {
                int from = line * width + x;
                written.set(from, from + w);
            }
        }
    }

    int writtenPixels() { return written.cardinality(); }

    void markBounds(int x, int y, int width, int height) {
        int right = x + width, bottom = y + height;
        for (int row = y / SIZE; row <= (bottom - 1) / SIZE; row++) {
            int top = row * SIZE;
            for (int column = x / SIZE; column <= (right - 1) / SIZE; column++) {
                int left = column * SIZE;
                add(row * columns + column, pack(Math.max(0, x - left), Math.max(0, y - top),
                        Math.min(SIZE, right - left), Math.min(SIZE, bottom - top)));
            }
        }
    }

    void merge(DamageTiles other) {
        written.or(other.written);
        for (int tile = other.next(0); tile >= 0; tile = other.next(tile + 1))
            add(tile, other.bounds[tile]);
    }

    private void add(int tile, int incoming) {
        int merged = incoming;
        if (touched.get(tile)) {
            int previous = bounds[tile];
            merged = pack(Math.min(left(previous), left(incoming)), Math.min(top(previous), top(incoming)),
                    Math.max(right(previous), right(incoming)), Math.max(bottom(previous), bottom(incoming)));
            pixels -= area(previous);
        }
        touched.set(tile);
        bounds[tile] = merged;
        pixels += area(merged);
    }

    int next(int start) { return touched.nextSetBit(start); }
    int preceding(int end) { return touched.previousSetBit(end); }
    int columns() { return columns; }
    int rows() { return rows; }
    int pixels() { return pixels; }
    boolean empty() { return touched.isEmpty(); }

    void clear() {
        touched.clear();
        written.clear();
        pixels = 0;
    }

    Rect rectangle(int tile) {
        int packed = bounds[tile];
        int x = (tile % columns) * SIZE + left(packed);
        int y = (tile / columns) * SIZE + top(packed);
        return new Rect(x, y, right(packed) - left(packed), bottom(packed) - top(packed));
    }

    private static int area(int value) { return (right(value) - left(value)) * (bottom(value) - top(value)); }
    private static int left(int value) { return value & MASK; }
    private static int top(int value) { return value >>> 6 & MASK; }
    private static int right(int value) { return value >>> 12 & MASK; }
    private static int bottom(int value) { return value >>> 18; }
    private static int pack(int left, int top, int right, int bottom) {
        return left | top << 6 | right << 12 | bottom << 18;
    }
}
