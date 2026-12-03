package io.github.externalvnc.repo.manager.rfb.codec;

import java.io.DataOutputStream;
import java.io.IOException;
import java.util.Objects;

/**
 * Immutable RFB PixelFormat (RFC 6143 §7.4).
 * Negotiated during connection initialization and held constant for the transport lifetime.
 */
public final class PixelFormat {
    public enum CpixelLayout { FULL_PIXEL, LOW_3_BYTES, HIGH_3_BYTES }

    public static final PixelFormat RGB565_LE = new PixelFormat(
            16, 16, false, true, 31, 63, 31, 11, 5, 0);
    public static final PixelFormat RGB888_LE = new PixelFormat(
            32, 24, false, true, 255, 255, 255, 16, 8, 0);

    private final int bitsPerPixel;
    private final int depth;
    private final boolean bigEndian;
    private final boolean trueColor;
    private final int redMax;
    private final int greenMax;
    private final int blueMax;
    private final int redShift;
    private final int greenShift;
    private final int blueShift;
    private final int bytesPerPixel;
    private final int cpixelBytes;
    private final CpixelLayout cpixelLayout;
    private final boolean rgb565Le;
    private final boolean rgb888Le;

    public PixelFormat(int bitsPerPixel, int depth, boolean bigEndian, boolean trueColor,
                       int redMax, int greenMax, int blueMax,
                       int redShift, int greenShift, int blueShift) {
        if (bitsPerPixel != 8 && bitsPerPixel != 16 && bitsPerPixel != 32) {
            throw new IllegalArgumentException("Unsupported bitsPerPixel=" + bitsPerPixel);
        }
        if (depth < 1 || depth > bitsPerPixel) {
            throw new IllegalArgumentException("Invalid depth=" + depth + " for bpp=" + bitsPerPixel);
        }
        if (!trueColor) {
            throw new IllegalArgumentException("Color-map pixel formats are not supported");
        }
        validateChannel("red", redMax, redShift, bitsPerPixel);
        validateChannel("green", greenMax, greenShift, bitsPerPixel);
        validateChannel("blue", blueMax, blueShift, bitsPerPixel);
        long redMask = channelMask(redMax, redShift);
        long greenMask = channelMask(greenMax, greenShift);
        long blueMask = channelMask(blueMax, blueShift);
        if ((redMask & greenMask) != 0L || (redMask & blueMask) != 0L || (greenMask & blueMask) != 0L) {
            throw new IllegalArgumentException("Overlapping RGB channel masks");
        }
        int effectiveBits = Long.bitCount(redMask) + Long.bitCount(greenMask) + Long.bitCount(blueMask);
        if (effectiveBits > depth) {
            throw new IllegalArgumentException("RGB effective bits " + effectiveBits + " exceed depth=" + depth);
        }

        this.bitsPerPixel = bitsPerPixel;
        this.depth = depth;
        this.bigEndian = bigEndian;
        this.trueColor = trueColor;
        this.redMax = redMax;
        this.greenMax = greenMax;
        this.blueMax = blueMax;
        this.redShift = redShift;
        this.greenShift = greenShift;
        this.blueShift = blueShift;
        this.bytesPerPixel = bitsPerPixel / 8;

        // RFC 6143 §7.7.6: CPIXEL is 3 bytes when true-colour, bpp == 32, depth <= 24,
        // and all RGB bits fit in either the least significant or most significant 3 bytes.
        CpixelLayout layout = CpixelLayout.FULL_PIXEL;
        int compressedBytes = bytesPerPixel;
        if (trueColor && bitsPerPixel == 32 && depth <= 24) {
            long mask = redMask | greenMask | blueMask;
            if ((mask & 0xFF00_0000L) == 0L) {
                layout = CpixelLayout.LOW_3_BYTES;
                compressedBytes = 3;
            } else if ((mask & 0x0000_00FFL) == 0L) {
                layout = CpixelLayout.HIGH_3_BYTES;
                compressedBytes = 3;
            }
        }
        this.cpixelLayout = layout;
        this.cpixelBytes = compressedBytes;
        this.rgb565Le = bitsPerPixel == 16 && !bigEndian
                && redMax == 31 && greenMax == 63 && blueMax == 31
                && redShift == 11 && greenShift == 5 && blueShift == 0;
        this.rgb888Le = bitsPerPixel == 32 && !bigEndian
                && redMax == 255 && greenMax == 255 && blueMax == 255
                && redShift == 16 && greenShift == 8 && blueShift == 0;
    }

    public static PixelFormat forFastColor(boolean fastColor) {
        return fastColor ? RGB565_LE : RGB888_LE;
    }

    private static void validateChannel(String name, int max, int shift, int bitsPerPixel) {
        if (max < 1 || max > 65535) {
            throw new IllegalArgumentException("Invalid " + name + "Max=" + max);
        }
        if ((max & (max + 1)) != 0) {
            throw new IllegalArgumentException("Non-contiguous " + name + "Max=" + max);
        }
        if (shift < 0 || shift >= bitsPerPixel) {
            throw new IllegalArgumentException("Invalid " + name + "Shift=" + shift);
        }
        int width = 32 - Integer.numberOfLeadingZeros(max);
        if (shift + width > bitsPerPixel) {
            throw new IllegalArgumentException("Channel " + name + " exceeds bpp=" + bitsPerPixel);
        }
    }

    private static long channelMask(int max, int shift) {
        return Integer.toUnsignedLong(max) << shift;
    }

    public int bitsPerPixel() { return bitsPerPixel; }
    public int depth() { return depth; }
    public boolean bigEndian() { return bigEndian; }
    public boolean trueColor() { return trueColor; }
    public int redMax() { return redMax; }
    public int greenMax() { return greenMax; }
    public int blueMax() { return blueMax; }
    public int redShift() { return redShift; }
    public int greenShift() { return greenShift; }
    public int blueShift() { return blueShift; }
    public int bytesPerPixel() { return bytesPerPixel; }
    public int cpixelBytes() { return cpixelBytes; }
    public CpixelLayout cpixelLayout() { return cpixelLayout; }
    public boolean isRgb565Le() { return rgb565Le; }
    public boolean isRgb888Le() { return rgb888Le; }

    public String label() {
        if (rgb565Le) return "RGB565";
        if (rgb888Le) return "RGB888";
        return bitsPerPixel + "bpp";
    }

    /** Writes an RFB SetPixelFormat client message (type 0, 20 bytes total). */
    public void writeSetPixelFormat(DataOutputStream out) throws IOException {
        out.writeByte(0);
        out.writeByte(0);
        out.writeByte(0);
        out.writeByte(0);
        out.writeByte(bitsPerPixel);
        out.writeByte(depth);
        out.writeByte(bigEndian ? 1 : 0);
        out.writeByte(trueColor ? 1 : 0);
        out.writeShort(redMax);
        out.writeShort(greenMax);
        out.writeShort(blueMax);
        out.writeByte(redShift);
        out.writeByte(greenShift);
        out.writeByte(blueShift);
        out.writeByte(0);
        out.writeByte(0);
        out.writeByte(0);
    }

    @Override public boolean equals(Object other) {
        if (this == other) return true;
        if (!(other instanceof PixelFormat that)) return false;
        return bitsPerPixel == that.bitsPerPixel && depth == that.depth
                && bigEndian == that.bigEndian && trueColor == that.trueColor
                && redMax == that.redMax && greenMax == that.greenMax && blueMax == that.blueMax
                && redShift == that.redShift && greenShift == that.greenShift && blueShift == that.blueShift;
    }

    @Override public int hashCode() {
        return Objects.hash(bitsPerPixel, depth, bigEndian, trueColor,
                redMax, greenMax, blueMax, redShift, greenShift, blueShift);
    }

    @Override public String toString() {
        return label() + "(" + bitsPerPixel + "bpp/" + depth + "d," + (bigEndian ? "BE" : "LE") + ")";
    }
}
