package io.github.externalvnc.repo.manager.rfb;

import java.util.BitSet;

/** Reader-owned validity for one framebuffer generation. Initial zeroes are never a seed. */
final class FrameCoverage {
    private final int width, size;
    private BitSet known;

    FrameCoverage(int width, int height) {
        this.width = width;
        size = width * height;
        known = new BitSet(size);
    }

    void mark(int x, int y, int w, int h) {
        if (known == null) return;
        if (x == 0 && y == 0 && w == width && (long) w * h == size) {
            known = null;
            return;
        }
        for (int row = y; row < y + h; row++) {
            int start = row * width + x;
            known.set(start, start + w);
        }
    }

    boolean isValid(int x, int y, int w, int h) {
        if (known == null) return true;
        for (int row = y; row < y + h; row++) {
            int start = row * width + x;
            int end = start + w;
            for (int bit = start; bit < end; bit++) {
                if (!known.get(bit)) return false;
            }
        }
        return true;
    }

    void copy(int sourceX, int sourceY, int x, int y, int w, int h, int[] pixels) {
        int step = y > sourceY ? -1 : 1;
        for (int i = 0; i < h; i++) {
            int row = step == 1 ? i : h - i - 1;
            int from = (sourceY + row) * width + sourceX;
            int to = (y + row) * width + x;
            System.arraycopy(pixels, from, pixels, to, w);
            if (known != null) {
                BitSet valid = known.get(from, from + w);
                known.clear(to, to + w);
                for (int begin = valid.nextSetBit(0); begin >= 0; ) {
                    int end = valid.nextClearBit(begin);
                    known.set(to + begin, to + end);
                    begin = valid.nextSetBit(end);
                }
            }
        }
    }

    boolean complete() {
        if (known != null && known.nextClearBit(0) >= size) known = null;
        return known == null;
    }
}
