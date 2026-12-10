package io.github.externalvnc.repo.manager.rfb.codec;

/** Header of one RFB FramebufferUpdate rectangle. */
public record RectangleHeader(int x, int y, int width, int height, int encodingId) {
    public long pixelCount() { return (long) width * height; }
}
