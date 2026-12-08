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
        int x = v.remoteX(left);
        int y = v.remoteY(top);
        int endX = v.remoteX(right - 0.01f) + 1;
        int endY = v.remoteY(bottom - 0.01f) + 1;
        return new NativeSurfaceGeometry(x, y, endX - x, endY - y,
                left, top, right - left, bottom - top);
    }
}
