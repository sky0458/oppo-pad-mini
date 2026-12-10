package io.github.externalvnc.repo.manager.rfb.codec;

/**
 * Unified pixel reader and color converter producing opaque ARGB8888 pixels.
 * Supports RGB565, RGB888, arbitrary true-color RFB PixelFormat, RFC 6143 ZRLE CPIXEL,
 * and big-endian ARD RGB555.
 */
public final class PixelReader {
    private PixelReader() { }

    public static int decodeRgb565(int value) {
        int r = (value >>> 11) & 31;
        int g = (value >>> 5) & 63;
        int b = value & 31;
        return 0xff000000
                | (((r << 3) | (r >>> 2)) << 16)
                | (((g << 2) | (g >>> 4)) << 8)
                | ((b << 3) | (b >>> 2));
    }

    public static int decodeRgb555(int value) {
        int r = (value >>> 10) & 31;
        int g = (value >>> 5) & 31;
        int b = value & 31;
        return 0xff000000
                | (((r << 3) | (r >>> 2)) << 16)
                | (((g << 3) | (g >>> 2)) << 8)
                | ((b << 3) | (b >>> 2));
    }

    public static int readRgb555BigEndian(byte[] data, int offset) {
        int word = ((data[offset] & 0xff) << 8) | (data[offset + 1] & 0xff);
        return decodeRgb555(word);
    }

    public static int readPixel(byte[] data, int offset, PixelFormat format) {
        if (format.isRgb565Le()) {
            int value = (data[offset] & 0xff) | ((data[offset + 1] & 0xff) << 8);
            return decodeRgb565(value);
        }
        if (format.isRgb888Le()) {
            return 0xff000000
                    | ((data[offset + 2] & 0xff) << 16)
                    | ((data[offset + 1] & 0xff) << 8)
                    | (data[offset] & 0xff);
        }
        int raw = readRawInteger(data, offset, format.bytesPerPixel(), format.bigEndian());
        return decodeTrueColor(raw, format);
    }

    /** Reads one RFC 6143 §7.7.6 CPIXEL according to the active PixelFormat layout and endianness. */
    public static int readCpixel(byte[] data, int offset, PixelFormat format) {
        PixelFormat.CpixelLayout layout = format.cpixelLayout();
        if (layout == PixelFormat.CpixelLayout.FULL_PIXEL) {
            return readPixel(data, offset, format);
        }
        if (format.isRgb888Le()) {
            return 0xff000000
                    | ((data[offset + 2] & 0xff) << 16)
                    | ((data[offset + 1] & 0xff) << 8)
                    | (data[offset] & 0xff);
        }
        int raw;
        int b0 = data[offset] & 0xff;
        int b1 = data[offset + 1] & 0xff;
        int b2 = data[offset + 2] & 0xff;
        if (layout == PixelFormat.CpixelLayout.LOW_3_BYTES) {
            raw = format.bigEndian()
                    ? (b0 << 16) | (b1 << 8) | b2
                    : b0 | (b1 << 8) | (b2 << 16);
        } else { // HIGH_3_BYTES
            raw = format.bigEndian()
                    ? (b0 << 24) | (b1 << 16) | (b2 << 8)
                    : (b0 << 8) | (b1 << 16) | (b2 << 24);
        }
        return decodeTrueColor(raw, format);
    }

    public static void decodeRow(byte[] src, int srcOffset, int[] dst, int dstOffset,
                                 int count, PixelFormat format) {
        if (format.isRgb565Le()) {
            for (int i = 0, p = srcOffset; i < count; i++, p += 2) {
                int value = (src[p] & 0xff) | ((src[p + 1] & 0xff) << 8);
                dst[dstOffset + i] = decodeRgb565(value);
            }
            return;
        }
        if (format.isRgb888Le()) {
            for (int i = 0, p = srcOffset; i < count; i++, p += 4) {
                dst[dstOffset + i] = 0xff000000
                        | ((src[p + 2] & 0xff) << 16)
                        | ((src[p + 1] & 0xff) << 8)
                        | (src[p] & 0xff);
            }
            return;
        }
        int stride = format.bytesPerPixel();
        boolean bigEndian = format.bigEndian();
        for (int i = 0, p = srcOffset; i < count; i++, p += stride) {
            int raw = readRawInteger(src, p, stride, bigEndian);
            dst[dstOffset + i] = decodeTrueColor(raw, format);
        }
    }

    public static void decodeRgb555BigEndianRow(byte[] src, int srcOffset, int[] dst, int dstOffset, int count) {
        for (int i = 0, p = srcOffset; i < count; i++, p += 2) {
            int word = ((src[p] & 0xff) << 8) | (src[p + 1] & 0xff);
            dst[dstOffset + i] = decodeRgb555(word);
        }
    }

    private static int readRawInteger(byte[] data, int offset, int bytes, boolean bigEndian) {
        return switch (bytes) {
            case 1 -> data[offset] & 0xff;
            case 2 -> bigEndian
                    ? ((data[offset] & 0xff) << 8) | (data[offset + 1] & 0xff)
                    : (data[offset] & 0xff) | ((data[offset + 1] & 0xff) << 8);
            case 4 -> bigEndian
                    ? ((data[offset] & 0xff) << 24)
                    | ((data[offset + 1] & 0xff) << 16)
                    | ((data[offset + 2] & 0xff) << 8)
                    | (data[offset + 3] & 0xff)
                    : (data[offset] & 0xff)
                    | ((data[offset + 1] & 0xff) << 8)
                    | ((data[offset + 2] & 0xff) << 16)
                    | ((data[offset + 3] & 0xff) << 24);
            default -> throw new IllegalArgumentException("Unsupported pixel byte width=" + bytes);
        };
    }

    private static int decodeTrueColor(int raw, PixelFormat format) {
        int r = scaleChannel((raw >>> format.redShift()) & format.redMax(), format.redMax());
        int g = scaleChannel((raw >>> format.greenShift()) & format.greenMax(), format.greenMax());
        int b = scaleChannel((raw >>> format.blueShift()) & format.blueMax(), format.blueMax());
        return 0xff000000 | (r << 16) | (g << 8) | b;
    }

    private static int scaleChannel(int value, int max) {
        if (max == 255) return value;
        if (max == 31) return (value << 3) | (value >>> 2);
        if (max == 63) return (value << 2) | (value >>> 4);
        return (value * 255 + (max >>> 1)) / max;
    }
}
