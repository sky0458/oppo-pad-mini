/*
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 *
 * Adapted from noVNC-ARD (ard/decoders/mvs-idct.js)
 * Repository: https://github.com/peetinc/noVNC-ARD
 * Commit: d699293635083c9e0c30c8f9480993865653772a
 * Original Copyright (c) 2026 Peet, Inc.
 * Modifications Copyright (c) 2026 Contributors to oppo-pad-mini
 */
package io.github.externalvnc.repo.manager.rfb.codec.ard.mvs;

/**
 * Integer 8x8 inverse DCT bit-exact port of libjpeg's {@code jpeg_idct_islow},
 * matching Apple's ScreenSharing.framework viewer and noVNC-ARD.
 * Uses an instance-scoped workspace so multiple decoder instances never share mutable state.
 */
public final class MvsIdct {
    private static final int CONST_BITS = 13;
    private static final int PASS1_BITS = 2;

    private static final int FIX_0_298631336 = 2446;
    private static final int FIX_0_390180644 = 3196;
    private static final int FIX_0_541196100 = 4433;
    private static final int FIX_0_765366865 = 6270;
    private static final int FIX_0_899976223 = 7373;
    private static final int FIX_1_175875602 = 9633;
    private static final int FIX_1_501321110 = 12299;
    private static final int FIX_1_847759065 = 15137;
    private static final int FIX_1_961570560 = 16069;
    private static final int FIX_2_053119869 = 16819;
    private static final int FIX_2_562915447 = 20995;
    private static final int FIX_3_072711026 = 25172;

    private final int[] ws = new int[64];

    /**
     * libjpeg 10-bit range limit table: level shift by +128 and clamp to [0, 255],
     * wrapping extreme out-of-range values identically to libjpeg's 10-bit table.
     */
    public static int rangeLimit(int v) {
        int masked = v & 0x3ff;
        if (masked < 128) return masked + 128;
        if (masked < 512) return 255;
        if (masked < 896) return 0;
        return masked - 896;
    }

    /** Bit-exact sample value for an 8x8 block containing only a dequantized DC coefficient. */
    public static int idctFlat(int dc) {
        return rangeLimit(((dc << PASS1_BITS) + (1 << (PASS1_BITS + 2))) >> (PASS1_BITS + 3));
    }

    /**
     * Performs 8x8 inverse DCT on 64 dequantized coefficients in natural order and writes
     * 64 level-shifted samples (0..255) in row-major order into {@code output}.
     */
    public void idct8x8(int[] block, int[] output) {
        int[] workspace = this.ws;

        // Pass 1: columns from input, results scaled up by PASS1_BITS
        for (int c = 0; c < 8; c++) {
            if (block[c + 8] == 0 && block[c + 16] == 0 && block[c + 24] == 0
                    && block[c + 32] == 0 && block[c + 40] == 0 && block[c + 48] == 0
                    && block[c + 56] == 0) {
                int dc = block[c] << PASS1_BITS;
                workspace[c] = dc;
                workspace[c + 8] = dc;
                workspace[c + 16] = dc;
                workspace[c + 24] = dc;
                workspace[c + 32] = dc;
                workspace[c + 40] = dc;
                workspace[c + 48] = dc;
                workspace[c + 56] = dc;
                continue;
            }

            int z2 = block[c + 16];
            int z3 = block[c + 48];
            int z1 = (z2 + z3) * FIX_0_541196100;
            int tmp2 = z1 - z3 * FIX_1_847759065;
            int tmp3 = z1 + z2 * FIX_0_765366865;

            z2 = block[c];
            z3 = block[c + 32];
            int tmp0 = (z2 + z3) << CONST_BITS;
            int tmp1 = (z2 - z3) << CONST_BITS;

            int tmp10 = tmp0 + tmp3;
            int tmp13 = tmp0 - tmp3;
            int tmp11 = tmp1 + tmp2;
            int tmp12 = tmp1 - tmp2;

            tmp0 = block[c + 56];
            tmp1 = block[c + 40];
            tmp2 = block[c + 24];
            tmp3 = block[c + 8];

            z1 = tmp0 + tmp3;
            z2 = tmp1 + tmp2;
            z3 = tmp0 + tmp2;
            int z4 = tmp1 + tmp3;
            int z5 = (z3 + z4) * FIX_1_175875602;

            tmp0 *= FIX_0_298631336;
            tmp1 *= FIX_2_053119869;
            tmp2 *= FIX_3_072711026;
            tmp3 *= FIX_1_501321110;
            z1 *= -FIX_0_899976223;
            z2 *= -FIX_2_562915447;
            z3 = z3 * -FIX_1_961570560 + z5;
            z4 = z4 * -FIX_0_390180644 + z5;

            tmp0 += z1 + z3;
            tmp1 += z2 + z4;
            tmp2 += z2 + z3;
            tmp3 += z1 + z4;

            int shift = CONST_BITS - PASS1_BITS;
            int round = 1 << (shift - 1);
            workspace[c]      = (tmp10 + tmp3 + round) >> shift;
            workspace[c + 56] = (tmp10 - tmp3 + round) >> shift;
            workspace[c + 8]  = (tmp11 + tmp2 + round) >> shift;
            workspace[c + 48] = (tmp11 - tmp2 + round) >> shift;
            workspace[c + 16] = (tmp12 + tmp1 + round) >> shift;
            workspace[c + 40] = (tmp12 - tmp1 + round) >> shift;
            workspace[c + 24] = (tmp13 + tmp0 + round) >> shift;
            workspace[c + 32] = (tmp13 - tmp0 + round) >> shift;
        }

        // Pass 2: rows from workspace, descaled by PASS1_BITS + 3
        int shift = CONST_BITS + PASS1_BITS + 3;
        int round = 1 << (shift - 1);
        for (int r = 0; r < 64; r += 8) {
            if (workspace[r + 1] == 0 && workspace[r + 2] == 0 && workspace[r + 3] == 0
                    && workspace[r + 4] == 0 && workspace[r + 5] == 0 && workspace[r + 6] == 0
                    && workspace[r + 7] == 0) {
                int dcVal = rangeLimit(((workspace[r] << CONST_BITS) + round) >> shift);
                output[r] = dcVal;
                output[r + 1] = dcVal;
                output[r + 2] = dcVal;
                output[r + 3] = dcVal;
                output[r + 4] = dcVal;
                output[r + 5] = dcVal;
                output[r + 6] = dcVal;
                output[r + 7] = dcVal;
                continue;
            }

            int z2 = workspace[r + 2];
            int z3 = workspace[r + 6];
            int z1 = (z2 + z3) * FIX_0_541196100;
            int tmp2 = z1 - z3 * FIX_1_847759065;
            int tmp3 = z1 + z2 * FIX_0_765366865;

            int tmp0 = (workspace[r] + workspace[r + 4]) << CONST_BITS;
            int tmp1 = (workspace[r] - workspace[r + 4]) << CONST_BITS;

            int tmp10 = tmp0 + tmp3;
            int tmp13 = tmp0 - tmp3;
            int tmp11 = tmp1 + tmp2;
            int tmp12 = tmp1 - tmp2;

            tmp0 = workspace[r + 7];
            tmp1 = workspace[r + 5];
            tmp2 = workspace[r + 3];
            tmp3 = workspace[r + 1];

            z1 = tmp0 + tmp3;
            z2 = tmp1 + tmp2;
            z3 = tmp0 + tmp2;
            int z4 = tmp1 + tmp3;
            int z5 = (z3 + z4) * FIX_1_175875602;

            tmp0 *= FIX_0_298631336;
            tmp1 *= FIX_2_053119869;
            tmp2 *= FIX_3_072711026;
            tmp3 *= FIX_1_501321110;
            z1 *= -FIX_0_899976223;
            z2 *= -FIX_2_562915447;
            z3 = z3 * -FIX_1_961570560 + z5;
            z4 = z4 * -FIX_0_390180644 + z5;

            tmp0 += z1 + z3;
            tmp1 += z2 + z4;
            tmp2 += z2 + z3;
            tmp3 += z1 + z4;

            output[r]     = rangeLimit((tmp10 + tmp3 + round) >> shift);
            output[r + 7] = rangeLimit((tmp10 - tmp3 + round) >> shift);
            output[r + 1] = rangeLimit((tmp11 + tmp2 + round) >> shift);
            output[r + 6] = rangeLimit((tmp11 - tmp2 + round) >> shift);
            output[r + 2] = rangeLimit((tmp12 + tmp1 + round) >> shift);
            output[r + 5] = rangeLimit((tmp12 - tmp1 + round) >> shift);
            output[r + 3] = rangeLimit((tmp13 + tmp0 + round) >> shift);
            output[r + 4] = rangeLimit((tmp13 - tmp0 + round) >> shift);
        }
    }
}
