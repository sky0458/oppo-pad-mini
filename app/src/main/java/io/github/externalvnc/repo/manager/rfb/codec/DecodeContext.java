package io.github.externalvnc.repo.manager.rfb.codec;

import java.util.Objects;
import java.util.function.LongSupplier;
import io.github.externalvnc.repo.manager.rfb.FramebufferState;

/** Per-transport context passed serially from the reader thread to each RectangleDecoder. */
public final class DecodeContext {
    private final PixelFormat pixelFormat;
    private final FramebufferState framebuffer;
    private final LongSupplier clock;
    private final boolean appleServer;

    public DecodeContext(PixelFormat pixelFormat, FramebufferState framebuffer,
                         LongSupplier clock, boolean appleServer) {
        this.pixelFormat = Objects.requireNonNull(pixelFormat, "pixelFormat");
        this.framebuffer = Objects.requireNonNull(framebuffer, "framebuffer");
        this.clock = Objects.requireNonNull(clock, "clock");
        this.appleServer = appleServer;
    }

    public PixelFormat pixelFormat() { return pixelFormat; }
    public FramebufferState framebuffer() { return framebuffer; }
    public long nowNanos() { return clock.getAsLong(); }
    public boolean appleServer() { return appleServer; }

    public void validateBounds(RectangleHeader header) throws DecodeException {
        if (!framebuffer.containsRect(header.x(), header.y(), header.width(), header.height())) {
            throw new DecodeException(DecodeException.Reason.INVALID_BOUNDS, header.encodingId(),
                    "Rectangle outside framebuffer: " + header.x() + "," + header.y()
                            + " " + header.width() + "x" + header.height()
                            + " in " + framebuffer.width() + "x" + framebuffer.height());
        }
    }
}
