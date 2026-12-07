package io.github.externalvnc.repo.manager.rfb.codec;

/**
 * Reader-owned, conservative bounding damage for large Zlib rectangles on a complete framebuffer.
 * No extra full surface: at most one decoded row. Dense or unchanged rectangles retain the
 * original whole-rectangle evidence (important for refresh and encoding-switch confirmation).
 */
final class ZlibRowDamage {
    private static final int MIN_PIXELS = 65_536;
    private int[] rowPixels = new int[0];
    private final NativePixelBridge nativePixels = new NativePixelBridge();
    private int width, height, left, right, top, bottom;
    private boolean comparing;

    void begin(int w, int h, boolean validBaseline) {
        width = w;
        height = h;
        left = w;
        right = bottom = 0;
        top = h;
        comparing = validBaseline && (long) w * h >= MIN_PIXELS;
        if (comparing && rowPixels.length < w) rowPixels = new int[w];
    }

    void writeStrip(byte[] src, int[] dst, int dstOffset, int stride, int firstRow,
                    int rows, PixelFormat format) {
        if (nativePixels.supports(width, rows, format)) {
            long bounds = nativePixels.write(src, dst, dstOffset, stride, width, rows, format, comparing);
            if (comparing && bounds != 0L) {
                record((int) (bounds >>> 48), (int) (bounds >>> 32) & 65535,
                        firstRow + ((int) (bounds >>> 16) & 65535),
                        firstRow + ((int) bounds & 65535));
            }
            return;
        }
        int rowStride = width * format.bytesPerPixel();
        for (int r = 0; r < rows; r++) {
            writeRow(src, r * rowStride, dst, dstOffset + r * stride, firstRow + r, format);
        }
    }

    String takeBackendNotice() { return nativePixels.takeNotice(); }

    String backend() { return nativePixels.backend(); }

    private void writeRow(byte[] src, int offset, int[] dst, int dstOffset, int row, PixelFormat format) {
        if (!comparing) {
            PixelReader.decodeRow(src, offset, dst, dstOffset, width, format);
            return;
        }
        PixelReader.decodeRow(src, offset, rowPixels, 0, width, format);
        int first = 0;
        while (first < width && rowPixels[first] == dst[dstOffset + first]) first++;
        if (first == width) return;
        int end = width;
        while (end > first + 1 && rowPixels[end - 1] == dst[dstOffset + end - 1]) end--;
        System.arraycopy(rowPixels, first, dst, dstOffset + first, end - first);
        record(first, end, row, row + 1);
    }

    private void record(int first, int end, int fromRow, int toRow) {
        left = Math.min(left, first);
        right = Math.max(right, end);
        top = Math.min(top, fromRow);
        bottom = toRow;
        // Once the bounding region is dense, stop comparing and use the original fast path.
        if (2L * (right - left) * (bottom - top) >= (long) width * height) comparing = false;
    }

    DecodeResult.DirtyRect bounds(int x, int y) {
        if (!comparing || top == height) return null;
        return new DecodeResult.DirtyRect(x + left, y + top, right - left, bottom - top);
    }

    void release() {
        rowPixels = new int[0];
        nativePixels.close();
        comparing = false;
    }
}
