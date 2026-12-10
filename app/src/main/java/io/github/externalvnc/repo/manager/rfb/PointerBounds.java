package io.github.externalvnc.repo.manager.rfb;

/** Immutable remote pointer viewport. A zero extent selects the full framebuffer. */
record PointerBounds(int x, int y, int width, int height) {
    static final PointerBounds FULL = new PointerBounds(0, 0, 0, 0);

    static PointerBounds of(int x, int y, int w, int h) {
        return w <= 0 || h <= 0 ? FULL : new PointerBounds(Math.max(0, x), Math.max(0, y), w, h);
    }

    static int advance(int position, int displacement) {
        return (int) Math.max(0L, Math.min(65535L, (long) position + displacement));
    }

    static int clamp(int point, int start, int extent, int frameSize) {
        int last = frameSize - 1;
        int min = Math.min(last, start);
        int max = extent == 0 ? last : (int) Math.min(last, (long) start + extent - 1);
        return Math.max(0, Math.max(min, Math.min(max, point)));
    }
}
