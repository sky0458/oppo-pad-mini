package io.github.externalvnc.controller;

import io.github.externalvnc.common.DesktopViewport;

/** Integer source crop plus bounded destination layout for Android compositor scaling. */
record NativeSurfaceGeometry(int x, int y, int width, int height,
                             int left, int top, int outputWidth, int outputHeight,
                             int bufferWidth, int bufferHeight) {
    NativeSurfaceGeometry(int x, int y, int width, int height, int left, int top,
                          int outputWidth, int outputHeight) {
        this(x, y, width, height, left, top, outputWidth, outputHeight, width, height);
    }

    NativeSurfaceGeometry forProfile(boolean gpu, io.github.externalvnc.common.RenderProfile profile) {
        if (!gpu || profile != io.github.externalvnc.common.RenderProfile.SMOOTH
                || outputWidth >= width || outputHeight >= height) return this;
        return new NativeSurfaceGeometry(x, y, width, height, left, top, outputWidth, outputHeight,
                outputWidth, outputHeight);
    }

    /** Validate the source extent and capacity for one packed RGBA row. */
    void requireVulkanCrop() {
        if (x < 0 || y < 0 || width <= 0 || height <= 0
                || (long) x + width > Integer.MAX_VALUE
                || (long) y + height > Integer.MAX_VALUE) {
            throw new IllegalArgumentException("Invalid Vulkan crop");
        }
    }

    void requireVulkanStaging(long stagingBytes) {
        requireVulkanCrop();
        if (stagingBytes < (long) width * 4) {
            throw new IllegalArgumentException("Invalid Vulkan staging capacity");
        }
    }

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
