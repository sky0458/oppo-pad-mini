package io.github.externalvnc.controller;

import android.graphics.Bitmap;
import io.github.externalvnc.common.DesktopViewport;
import io.github.externalvnc.common.FrameRegion;
import io.github.externalvnc.service.SessionService.Frame;

/** Main-thread image shared by the Pad and its optional Presentation. */
final class DesktopImage {
    Bitmap bitmap;
    String message, overlay;
    long frameEpoch, frameGeneration, frameSequence, decodedAtNs;
    boolean frameStalled;
    boolean rebuildOnNextSeed;
    int scaleMode, cropX, cropY, cropWidth, cropHeight, cursorX, cursorY;
    float cursorScale = 1f;

    DesktopViewport viewport(int width, int height) {
        return new DesktopViewport(bitmap == null ? 0 : bitmap.getWidth(),
                bitmap == null ? 0 : bitmap.getHeight(), width, height,
                cropX, cropY, cropWidth, cropHeight, scaleMode);
    }

    void apply(Frame frame) {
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
        frameEpoch = frame.epoch;
        frameGeneration = frame.generation;
        frameSequence = frame.sequence;
        decodedAtNs = frame.decodedAtNs;
        message = null;
    }
}
