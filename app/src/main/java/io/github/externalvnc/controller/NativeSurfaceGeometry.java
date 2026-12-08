package io.github.externalvnc.controller;

import io.github.externalvnc.common.DesktopViewport;

/** Integer source crop plus bounded destination layout for Android compositor scaling. */
record NativeSurfaceGeometry(int x, int y, int width, int height,
                             int left, int top, int outputWidth, int outputHeight) {
    static NativeSurfaceGeometry of(DesktopViewport v, int viewWidth, int viewHeight) {
        if (v.width <= 0 || v.height <= 0 || viewWidth <= 0 || viewHeight <= 0) return null;
        int left = Math.max(0, Math.round(v.left));
        int top = Math.max(0, Math.round(v.top));
        int right = Math.min(viewWidth, Math.round(v.right));
        int bottom = Math.min(viewHeight, Math.round(v.bottom));
        if (right <= left || bottom <= top) return null;
        return crop(v, viewWidth, viewHeight, left, top, right, bottom);
    }

    private static NativeSurfaceGeometry crop(DesktopViewport v, int viewWidth, int viewHeight,
                                               int left, int top, int right, int bottom) {
        // Rounding the destination must not crop pixels from an uncropped FIT/STRETCH.
        int x = v.left < 0 ? v.remoteX(0) : v.x;
        int y = v.top < 0 ? v.remoteY(0) : v.y;
        int endX = v.right > viewWidth ? v.remoteX(viewWidth - 0.01f) + 1 : v.x + v.width;
        int endY = v.bottom > viewHeight ? v.remoteY(viewHeight - 0.01f) + 1 : v.y + v.height;
        return new NativeSurfaceGeometry(x, y, endX - x, endY - y,
                left, top, right - left, bottom - top);
    }
}
