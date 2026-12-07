package io.github.externalvnc.repo.manager.rfb.codec;

import java.nio.ByteBuffer;

/**
 * Optional kernel-only backend. The reader still owns the sole Java canonical framebuffer.
 * JNI never retains Java pointers or pins that surface. Scratch is transport scoped and bounded.
 */
final class NativePixelBridge {
    private static final int INPUT_BYTES = 256 * 1024;
    private static final int MAX_ROW_PIXELS = 16_384;
    private static final int SCRATCH_BYTES = INPUT_BYTES * 3 + MAX_ROW_PIXELS * 4;
    private static final int BACKEND = load();
    private ByteBuffer scratch;
    private boolean executed;

    private static int load() {
        if (!Boolean.parseBoolean(System.getProperty("externalvnc.nativePixels", "true"))) return 0;
        try {
            System.loadLibrary("external_vnc_core");
            int version = nativeVersion();
            return version == 1 || version == 2 ? version : 0;
        } catch (LinkageError | SecurityException unavailable) {
            return 0;
        }
    }

    static boolean available() { return BACKEND != 0; }

    boolean supports(int width, int rows, PixelFormat format) {
        return BACKEND != 0 && width > 0 && width <= MAX_ROW_PIXELS && rows > 0 && rows <= 65535
                && (format.isRgb565Le() || format.isRgb888Le())
                && (long) width * rows * format.bytesPerPixel() <= INPUT_BYTES;
    }

    long write(byte[] src, int[] dst, int offset, int stride, int width, int rows,
               PixelFormat format, boolean compare) {
        long bounds = nativeWrite(src, dst, offset, stride, width, rows, format.bytesPerPixel(), compare, scratch());
        if (bounds < 0L) throw new IllegalStateException("Invalid native pixel strip");
        executed = true;
        return bounds;
    }

    String backend() {
        if (!executed) return "JAVA";
        return BACKEND == 2 ? "NATIVE_NEON" : "NATIVE_SCALAR";
    }

    ByteBuffer scratch() {
        if (scratch == null) scratch = ByteBuffer.allocateDirect(SCRATCH_BYTES);
        return scratch;
    }

    void close() { scratch = null; }

    private static native int nativeVersion();
    // A null source consumes the already-inflated first region of the direct scratch.
    private static native long nativeWrite(byte[] src, int[] dst, int offset, int stride, int width,
                                           int rows, int format, boolean compare, ByteBuffer scratch);
}
