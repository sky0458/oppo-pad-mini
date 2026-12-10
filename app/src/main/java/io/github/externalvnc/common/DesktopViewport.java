package io.github.externalvnc.common;

/** Geometry of one rendered frame. Source and destination rectangles use exclusive right/bottom edges. */
public final class DesktopViewport {
    public final int x, y, width, height;
    public final float left, top, right, bottom;
    private final int viewWidth, viewHeight;

    public DesktopViewport(int frameWidth, int frameHeight, int viewWidth, int viewHeight,
                           int cropX, int cropY, int cropWidth, int cropHeight, int scaleMode) {
        this.viewWidth = viewWidth;
        this.viewHeight = viewHeight;
        boolean cropped = cropWidth > 0 && cropHeight > 0;
        x = cropped ? Math.min(Math.max(0, cropX), Math.max(0, frameWidth - 1)) : 0;
        y = cropped ? Math.min(Math.max(0, cropY), Math.max(0, frameHeight - 1)) : 0;
        width = cropped ? Math.min(frameWidth - x, cropWidth) : frameWidth;
        height = cropped ? Math.min(frameHeight - y, cropHeight) : frameHeight;
        float sx = viewWidth / (float) Math.max(1, width);
        float sy = viewHeight / (float) Math.max(1, height);
        float scale = scaleMode == 1 ? Math.max(sx, sy) : Math.min(sx, sy);
        float w = scaleMode == 2 ? viewWidth : width * scale;
        float h = scaleMode == 2 ? viewHeight : height * scale;
        left = (viewWidth - w) / 2f;
        top = (viewHeight - h) / 2f;
        right = left + w;
        bottom = top + h;
    }

    public boolean contains(float px, float py) {
        return width > 0 && height > 0 && px >= Math.max(0, left) && py >= Math.max(0, top)
                && px < Math.min(right, viewWidth) && py < Math.min(bottom, viewHeight);
    }

    public int remoteX(float px) { return remote(px, x, width, left, right, viewWidth); }
    public int remoteY(float py) { return remote(py, y, height, top, bottom, viewHeight); }

    private static int remote(float pixel, int origin, int size, float start, float end, int limit) {
        if (size == 0 || end <= start) return origin;
        double ratio = size / (double) (end - start);
        int first = (int) Math.floor((Math.max(0, start) - start) * ratio);
        int last = (int) Math.ceil((Math.min(end, limit) - start) * ratio) - 1;
        int mapped = (int) Math.floor((pixel - start) * ratio);
        return origin + Math.max(first, Math.min(Math.min(size - 1, last), mapped));
    }

    public float localX(int remote) { return left + (remote - x + .5f) * (right - left) / width; }
    public float localY(int remote) { return top + (remote - y + .5f) * (bottom - top) / height; }
}
