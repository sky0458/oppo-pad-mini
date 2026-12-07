package io.github.externalvnc.repo.manager.rfb.codec;

import java.nio.ByteBuffer;
import java.util.zip.DataFormatException;

/**
 * Reader-owned persistent system-zlib candidate. Native state lives in a fixed direct buffer;
 * zlib allocations are capped and explicitly released. No Java array is pinned across calls.
 */
final class NativeZlibInflater implements ZlibInflateAccess {
    private static final int OUTPUT_BYTES = 256 * 1024;
    private final NativePixelBridge pixels;
    private final ByteBuffer state;
    private int remaining, status;
    private boolean closed;

    private NativeZlibInflater(NativePixelBridge pixels) {
        this.pixels = pixels;
        state = NativePixelBridge.allocate(NativePixelBridge.STATE_BYTES);
    }

    static NativeZlibInflater create(NativePixelBridge pixels, PixelFormat format) {
        if (!pixels.prepared() || !(format.isRgb565Le() || format.isRgb888Le())
                || !Boolean.parseBoolean(System.getProperty("externalvnc.nativeZlib", "true"))) return null;
        var stream = new NativeZlibInflater(pixels);
        if (stream.state == null) return null;
        try {
            if (nativeInit(stream.state)) return stream;
        } catch (LinkageError unavailable) {
            // No compressed input consumed yet.
        }
        NativePixelBridge.release(stream.state);
        return null;
    }

    @Override public int getRemaining() { return remaining; }
    @Override public boolean needsInput() { return remaining == 0; }
    @Override public boolean needsDictionary() { return status == 2; }
    @Override public boolean finished() { return status == 1; }

    @Override public void setInput(byte[] source, int offset, int length) {
        if (closed || remaining != 0 || !nativeFeed(state, source, offset, length))
            throw new IllegalStateException("Invalid native zlib input");
        remaining = length;
    }

    @Override public int inflate(byte[] dest, int offset, int length) throws DataFormatException {
        if (closed) throw new IllegalStateException("Native zlib closed");
        if (finished() || needsDictionary()) return 0;
        int limit = dest == null ? OUTPUT_BYTES - offset : OUTPUT_BYTES;
        long step = nativeStep(state, pixels.scratch(), dest, offset, Math.min(length, limit));
        status = (short) (step >>> 48);
        remaining = (int) (step >>> 32) & 65535;
        if (status != 0 && status != 1 && status != 2 && status != -5)
            throw new DataFormatException("Native zlib status=" + status);
        return (int) step;
    }

    @Override public void close() {
        if (closed) return;
        closed = true;
        try { nativeClose(state); }
        finally { NativePixelBridge.release(state); }
    }

    private static native boolean nativeInit(ByteBuffer state);
    private static native boolean nativeFeed(ByteBuffer state, byte[] input, int offset, int length);
    private static native long nativeStep(ByteBuffer state, ByteBuffer scratch, byte[] dest, int offset, int length);
    private static native void nativeClose(ByteBuffer state);
}
