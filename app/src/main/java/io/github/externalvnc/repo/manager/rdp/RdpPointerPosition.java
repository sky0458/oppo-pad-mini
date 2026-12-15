package io.github.externalvnc.repo.manager.rdp;

/** Coordinates and retained fractional relative motion, under the RDP input monitor. */
final class RdpPointerPosition {
    private int x, y, left, top, width, height, fullWidth, fullHeight;
    private float fineX, fineY;

    void geometry(int w, int h) {
        fullWidth = w;
        fullHeight = h;
        bounds(0, 0, w, h);
        x = w / 2;
        y = h / 2;
    }

    void bounds(int cropX, int cropY, int cropW, int cropH) {
        if (cropX < 0 || cropY < 0 || cropW <= 0 || cropH <= 0
                || (long) cropX + cropW > fullWidth || (long) cropY + cropH > fullHeight) {
            cropX = cropY = 0;
            cropW = fullWidth;
            cropH = fullHeight;
        }
        left = cropX;
        top = cropY;
        width = cropW;
        height = cropH;
        x = clamp(x, left, width);
        y = clamp(y, top, height);
        resetMotion();
    }

    void resetMotion() { fineX = fineY = 0; }
    int x() { return x; }
    int y() { return y; }

    boolean absolute(int nextX, int nextY) {
        nextX = clamp(nextX, left, width);
        nextY = clamp(nextY, top, height);
        if (x == nextX && y == nextY) return false;
        x = nextX;
        y = nextY;
        return true;
    }

    boolean relative(float dx, float dy) {
        if (!Float.isFinite(dx) || !Float.isFinite(dy)) return false;
        fineX = Math.max(-4096, Math.min(4096, fineX + dx));
        fineY = Math.max(-4096, Math.min(4096, fineY + dy));
        int stepX = Math.round(fineX), stepY = Math.round(fineY);
        fineX -= stepX;
        fineY -= stepY;
        return absolute(x + stepX, y + stepY);
    }

    private static int clamp(int n, int offset, int extent) {
        return Math.max(offset, Math.min(n, offset + Math.max(0, extent - 1)));
    }
}
