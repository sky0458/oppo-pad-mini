package io.github.externalvnc.common;

public final class FrameRegion {
    public final int x, y, width, height;
    public final int[] argb;
    public final int offset, stride;

    public FrameRegion(int x, int y, int width, int height, int[] argb) {
        this(x, y, width, height, argb, 0, width);
    }

    /** A region may reference a packed slice of the capture's shared, leased pixel array. */
    public FrameRegion(int x, int y, int width, int height, int[] argb, int offset, int stride) {
        this.x = x;
        this.y = y;
        this.width = width;
        this.height = height;
        this.argb = argb;
        this.offset = offset;
        this.stride = stride;
    }

    public int pixelCount() { return width * height; }

    public boolean isPackedArray() { return offset == 0 && stride == width && argb.length == pixelCount(); }
}
