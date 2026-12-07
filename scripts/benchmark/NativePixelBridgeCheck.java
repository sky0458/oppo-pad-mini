package io.github.externalvnc.repo.manager.rfb.codec;

import java.util.Arrays;

/** Executed with -Xcheck:jni and an actual host shared library, not a mocked loader. */
public final class NativePixelBridgeCheck {
    public static void main(String[] args) {
        for (PixelFormat format : new PixelFormat[]{PixelFormat.RGB565_LE, PixelFormat.RGB888_LE}) {
            var kernel = new NativePixelBridge();
            if (!kernel.prepare()) throw new AssertionError("Native scratch unavailable");
            int width = 637, rows = 11, stride = 641, offset = 5;
            byte[] src = new byte[width * rows * format.bytesPerPixel()];
            for (int i = 0; i < src.length; i++) src[i] = (byte) (i * 71 + 17);
            int[] expected = new int[offset + stride * rows + 3];
            int[] actual = expected.clone();
            if (!kernel.supports(width, rows, format)) throw new AssertionError("JNI backend absent");
            for (int r = 0; r < rows; r++) PixelReader.decodeRow(src, r * width * format.bytesPerPixel(),
                    expected, offset + r * stride, width, format);
            kernel.write(src, actual, offset, stride, width, rows, format, false);
            if (!Arrays.equals(expected, actual)) throw new AssertionError("dense strip mismatch");
            if (kernel.write(src, actual, offset, stride, width, rows, format, true) != 0L)
                throw new AssertionError("identical strip reported damage");
            int first = (3 * width + 17) * format.bytesPerPixel();
            int last = (9 * width + 634) * format.bytesPerPixel();
            src[first] ^= 127;
            src[last] ^= 127;
            long bounds = kernel.write(src, actual, offset, stride, width, rows, format, true);
            long wanted = (17L << 48) | (635L << 32) | (3L << 16) | 10L;
            if (bounds != wanted) throw new AssertionError("inexact damage " + Long.toHexString(bounds));
            for (int r = 0; r < rows; r++) PixelReader.decodeRow(src, r * width * format.bytesPerPixel(),
                    expected, offset + r * stride, width, format);
            if (!Arrays.equals(expected, actual)) throw new AssertionError("sparse strip mismatch");
            try {
                kernel.write(src, actual, actual.length, stride, width, rows, format, true);
                throw new AssertionError("invalid bounds accepted");
            } catch (IllegalStateException expectedError) {
                if (!Arrays.equals(expected, actual)) throw new AssertionError("invalid write changed pixels");
            }
            if (!kernel.backend().startsWith("NATIVE_"))
                throw new AssertionError("backend evidence missing");
            kernel.close();
            System.out.println("PASS JNI exact pixel/damage and bounds " + format.label());
        }
    }
}
