package io.github.externalvnc.repo.manager.rfb.codec;

import java.io.DataInputStream;
import java.io.IOException;

/**
 * Decodes one RFB pixel rectangle for a single physical transport.
 * Stateful decoders (e.g. Zlib, ZRLE, ARD Thousands, future MVS) are invoked serially
 * on the transport's reader thread and must release native/buffer state in close().
 */
public interface RectangleDecoder extends AutoCloseable {
    int encodingId();

    /**
     * Reads rectangle payload from {@code in}, writes decoded ARGB8888 pixels into
     * {@link DecodeContext#framebuffer()}, and marks valid coverage only after full success.
     */
    DecodeResult decode(DataInputStream in, RectangleHeader header, DecodeContext context) throws IOException;

    /** Notifies stateful decoders when framebuffer geometry changes without clearing server-shared caches. */
    default void onResize(int width, int height) { }

    /**
     * Notifies stateful decoders when the active display or multi-display layout changes,
     * including same-size display switches where width and height remain identical.
     */
    default void onLayoutChanged(long layoutGeneration) { }

    @Override default void close() { }
}
