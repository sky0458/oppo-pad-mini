/*
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 *
 * Adapted from noVNC-ARD (ard/decoders/mvs-tables.js)
 * Repository: https://github.com/peetinc/noVNC-ARD
 * Commit: d699293635083c9e0c30c8f9480993865653772a
 * Original Copyright (c) 2026 Peet, Inc.
 * Modifications Copyright (c) 2026 Contributors to oppo-pad-mini
 */
package io.github.externalvnc.repo.manager.rfb.codec.ard.mvs;

/**
 * Static lookup tables for Apple ARD MVS (encoding 1011): JPEG zigzag order,
 * default luma/chroma quantization tables, and libjpeg jdcolor.c fixed-point YCbCr-to-RGB tables.
 */
public final class MvsTables {
    /** Standard JPEG zigzag (libjpeg jpeg_natural_order): zigzag index -> natural (row * 8 + col). */
    public static final int[] ZIGZAG = {
            0,  1,  8, 16,  9,  2,  3, 10, 17, 24, 32, 25, 18, 11,  4,  5,
            12, 19, 26, 33, 40, 48, 41, 34, 27, 20, 13,  6,  7, 14, 21, 28,
            35, 42, 49, 56, 57, 50, 43, 36, 29, 22, 15, 23, 30, 37, 44, 51,
            58, 59, 52, 45, 38, 31, 39, 46, 53, 60, 61, 54, 47, 55, 62, 63
    };

    /** Default luma quantization table in natural order (matching MVS wire format). */
    public static final int[] DEFAULT_LUMA_QUANT = {
            16, 11, 11, 14, 24, 22, 24, 33,
            11, 12, 11, 11, 26, 18, 19, 23,
            13, 13, 14, 24, 20, 21, 22, 28,
            13, 17, 14, 21, 23, 25, 34, 34,
            17, 22, 18, 25, 31, 32, 34, 44,
            24, 20, 17, 27, 35, 40, 44, 54,
            30, 35, 28, 30, 34, 44, 54, 64,
            35, 30, 33, 38, 45, 55, 65, 75
    };

    /** Default chroma quantization table in natural order (matching MVS wire format). */
    public static final int[] DEFAULT_CHROMA_QUANT = {
            19, 19, 24, 47, 76, 99, 99, 99,
            19, 21, 26, 66, 99, 99, 99, 99,
            24, 26, 56, 99, 99, 99, 99, 99,
            47, 66, 99, 99, 99, 99, 99, 99,
            76, 99, 99, 99, 99, 99, 99, 99,
            99, 99, 99, 99, 99, 99, 99, 99,
            99, 99, 99, 99, 99, 99, 99, 99,
            99, 99, 99, 99, 99, 99, 99, 99
    };

    /** YCbCr -> RGB fixed-point tables (libjpeg jdcolor.c, 16-bit fixed point), indexed by 0..255. */
    public static final int[] CR_R_TAB = new int[256];
    public static final int[] CB_B_TAB = new int[256];
    public static final int[] CR_G_TAB = new int[256];
    public static final int[] CB_G_TAB = new int[256];

    static {
        for (int i = 0; i < 256; i++) {
            int x = i - 128;
            CR_R_TAB[i] = (91881 * x + 32768) >> 16;   // 1.40200
            CB_B_TAB[i] = (116130 * x + 32768) >> 16;  // 1.77200
            CR_G_TAB[i] = -46802 * x;                  // 0.71414
            CB_G_TAB[i] = -22554 * x + 32768;          // 0.34414
        }
    }

    private MvsTables() { }

    public static int clamp255(int v) {
        return v < 0 ? 0 : (v > 255 ? 255 : v);
    }

    /** Packs opaque ARGB8888 (0xFFRRGGBB) matching FramebufferState's Android ARGB_8888 format. */
    public static int packArgb(int r, int g, int b) {
        return 0xff000000 | (r << 16) | (g << 8) | b;
    }

    /** Converts level-shifted YCbCr samples (0..255) to opaque ARGB8888 using libjpeg fixed-point math. */
    public static int yCbCrToArgb(int y, int cb, int cr) {
        int r = clamp255(y + CR_R_TAB[cr]);
        int g = clamp255(y + ((CB_G_TAB[cb] + CR_G_TAB[cr]) >> 16));
        int b = clamp255(y + CB_B_TAB[cb]);
        return packArgb(r, g, b);
    }

    /** Truncates an integer value to signed int8 [-128, 127], matching C/JS int8 wrap semantics. */
    public static byte toInt8(int v) {
        return (byte) v;
    }
}
