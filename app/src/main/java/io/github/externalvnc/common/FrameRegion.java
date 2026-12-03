package io.github.externalvnc.common;

public final class FrameRegion {
    public final int x, y, width, height;
    public final int[] argb;

    public FrameRegion(int x, int y, int width, int height, int[] argb) {
        this.x = x;
        this.y = y;
        this.width = width;
        this.height = height;
        this.argb = argb;
    }
}
