package io.github.externalvnc.controller;

import android.graphics.Bitmap;
import io.github.externalvnc.common.DesktopViewport;
import io.github.externalvnc.common.FrameRegion;
import io.github.externalvnc.common.FrameRefreshState;
import io.github.externalvnc.service.SessionService.Frame;

/** Main-thread image shared by the Pad and its optional Presentation. */
final class DesktopImage {
    io.github.externalvnc.common.RenderProfile renderProfile = io.github.externalvnc.common.RenderProfile.ORIGINAL;
    final VulkanViewerPolicy vulkan = new VulkanViewerPolicy();
    Bitmap bitmap;
    boolean nativeMode, nativeFrame;
    int nativeWidth, nativeHeight;
    String message, overlay;
    long frameEpoch, frameGeneration, frameSequence, decodedAtNs;
    boolean frameStalled;
    boolean rebuildOnNextSeed;
    int scaleMode, cropX, cropY, cropWidth, cropHeight, cursorX, cursorY;
    float cursorScale = 1f;

    DesktopViewport viewport(int width, int height) {
        return new DesktopViewport(width(), height(), width, height,
                cropX, cropY, cropWidth, cropHeight, scaleMode);
    }

    /** Preserve the existing overlay while a refresh is in progress. */
    boolean updateRefreshState(FrameRefreshState state) {
        if (state == FrameRefreshState.REFRESHING) return false;
        boolean stalled = state == FrameRefreshState.STALLED;
        if (frameStalled == stalled) return false;
        frameStalled = stalled;
        return true;
    }

    boolean hasFrame() { return nativeMode ? nativeFrame : bitmap != null; }
    int width() { return nativeMode ? nativeWidth : bitmap == null ? 0 : bitmap.getWidth(); }
    int height() { return nativeMode ? nativeHeight : bitmap == null ? 0 : bitmap.getHeight(); }

    boolean matches(Frame frame) {
        return hasFrame() && width() == frame.width && height() == frame.height
                && frameEpoch == frame.epoch && frameGeneration == frame.generation;
    }

    void prepareNative(Frame frame) {
        if (!nativeMode || nativeWidth != frame.width || nativeHeight != frame.height
                || frameEpoch != frame.epoch || frameGeneration != frame.generation) nativeFrame = false;
        bitmap = null; // Legacy hardware Canvas may still own its old immutable reference; never recycle it here.
        nativeMode = true;
        nativeWidth = frame.width;
        nativeHeight = frame.height;
    }

    void appliedNative(Frame frame) {
        nativeFrame = true;
        rebuildOnNextSeed = false;
        record(frame);
    }

    void clear() {
        bitmap = null;
        nativeMode = nativeFrame = false;
        nativeWidth = nativeHeight = 0;
    }

    void apply(Frame frame) {
        if (nativeMode) clear();
        if (frame.pixels != null) {
            Bitmap target = bitmap;
            if (rebuildOnNextSeed || target == null || target.getWidth() != frame.width || target.getHeight() != frame.height)
                target = Bitmap.createBitmap(frame.width, frame.height, Bitmap.Config.ARGB_8888);
            target.setPixels(frame.pixels, 0, frame.width, 0, 0, frame.width, frame.height);
            bitmap = target;
            rebuildOnNextSeed = false;
        } else {
            for (FrameRegion region : frame.regions)
                bitmap.setPixels(region.argb, region.offset, region.stride, region.x, region.y, region.width, region.height);
        }
        record(frame);
    }

    private void record(Frame frame) {
        frameEpoch = frame.epoch;
        frameGeneration = frame.generation;
        frameSequence = frame.sequence;
        decodedAtNs = frame.decodedAtNs;
        message = null;
    }
}
