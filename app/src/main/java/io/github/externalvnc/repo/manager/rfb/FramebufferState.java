package io.github.externalvnc.repo.manager.rfb;

import io.github.externalvnc.common.FrameRegion;
import io.github.externalvnc.repo.manager.rfb.codec.DecodeException;
import io.github.externalvnc.repo.manager.rfb.codec.EncodingId;

/**
 * Reader-owned framebuffer pixels, validity coverage, generation and frame sequence.
 * Initial zeroes are never publishable until every pixel of the current generation is valid.
 */
public final class FramebufferState {
    public static final int MAX_PIXELS = 16_777_216;

    private volatile int width;
    private volatile int height;
    private volatile long generation;
    private long sequence;
    private int[] pixels;
    private FrameCoverage coverage;
    private boolean tainted;

    public int width() { return width; }
    public int height() { return height; }
    public long generation() { return generation; }
    public long sequence() { return sequence; }
    public long nextSequence() { return ++sequence; }
    public int[] pixels() { return pixels; }
    public boolean isTainted() { return tainted; }

    /** Replaces the framebuffer buffer and advances generation. */
    public long resize(int nextWidth, int nextHeight) throws DecodeException {
        if (nextWidth < 1 || nextHeight < 1 || (long) nextWidth * nextHeight > MAX_PIXELS) {
            throw new DecodeException(DecodeException.Reason.INVALID_BOUNDS, EncodingId.DESKTOP_SIZE,
                    "Invalid framebuffer " + nextWidth + "x" + nextHeight);
        }
        width = nextWidth;
        height = nextHeight;
        pixels = new int[nextWidth * nextHeight];
        coverage = new FrameCoverage(nextWidth, nextHeight);
        tainted = false;
        return ++generation;
    }

    public boolean containsRect(int x, int y, int w, int h) {
        return pixels != null && w > 0 && h > 0 && x >= 0 && y >= 0
                && (long) x + w <= width && (long) y + h <= height;
    }

    public void markValid(int x, int y, int w, int h) {
        if (coverage != null) coverage.mark(x, y, w, h);
    }

    public boolean isValid(int x, int y, int w, int h) {
        return !tainted && containsRect(x, y, w, h) && coverage != null && coverage.isValid(x, y, w, h);
    }

    public void copyRect(int sourceX, int sourceY, int x, int y, int w, int h) throws DecodeException {
        if (!containsRect(x, y, w, h) || !containsRect(sourceX, sourceY, w, h)) {
            throw new DecodeException(DecodeException.Reason.INVALID_BOUNDS, EncodingId.COPY_RECT,
                    "CopyRect outside framebuffer");
        }
        coverage.copy(sourceX, sourceY, x, y, w, h, pixels);
    }

    /** Marks the current framebuffer state untrustworthy after a decode or protocol failure. */
    public void markTainted() { tainted = true; }

    public boolean isComplete() {
        return !tainted && coverage != null && coverage.complete();
    }

    public FrameRegion snapshotRegion(int x, int y, int w, int h) {
        int[] copy = new int[w * h];
        for (int row = 0; row < h; row++) {
            System.arraycopy(pixels, (y + row) * width + x, copy, row * w, w);
        }
        return new FrameRegion(x, y, w, h, copy);
    }
}
