/*
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 *
 * Adapted from noVNC-ARD (ard/decoders/mvs-huffman.js)
 * Repository: https://github.com/peetinc/noVNC-ARD
 * Commit: d699293635083c9e0c30c8f9480993865653772a
 * Original Copyright (c) 2026 Peet, Inc.
 * Modifications Copyright (c) 2026 Contributors to oppo-pad-mini
 */
package io.github.externalvnc.repo.manager.rfb.codec.ard.mvs;

import io.github.externalvnc.repo.manager.rfb.codec.DecodeException;
import io.github.externalvnc.repo.manager.rfb.codec.EncodingId;
import java.util.Arrays;

/**
 * Apple ARD MVS Huffman AC decoder using standard JPEG ITU-T T.81 Table K.5 (AC Luminance).
 */
public final class MvsHuffmanDecoder {
    private static final int[] AC_LUMINANCE_BITS = {
            0, 2, 1, 3, 3, 2, 4, 3, 5, 5, 4, 4, 0, 0, 1, 125
    };

    private static final int[] AC_LUMINANCE_VALUES = {
            0x01, 0x02, 0x03, 0x00, 0x04, 0x11, 0x05, 0x12,
            0x21, 0x31, 0x41, 0x06, 0x13, 0x51, 0x61, 0x07,
            0x22, 0x71, 0x14, 0x32, 0x81, 0x91, 0xA1, 0x08,
            0x23, 0x42, 0xB1, 0xC1, 0x15, 0x52, 0xD1, 0xF0,
            0x24, 0x33, 0x62, 0x72, 0x82, 0x09, 0x0A, 0x16,
            0x17, 0x18, 0x19, 0x1A, 0x25, 0x26, 0x27, 0x28,
            0x29, 0x2A, 0x34, 0x35, 0x36, 0x37, 0x38, 0x39,
            0x3A, 0x43, 0x44, 0x45, 0x46, 0x47, 0x48, 0x49,
            0x4A, 0x53, 0x54, 0x55, 0x56, 0x57, 0x58, 0x59,
            0x5A, 0x63, 0x64, 0x65, 0x66, 0x67, 0x68, 0x69,
            0x6A, 0x73, 0x74, 0x75, 0x76, 0x77, 0x78, 0x79,
            0x7A, 0x83, 0x84, 0x85, 0x86, 0x87, 0x88, 0x89,
            0x8A, 0x92, 0x93, 0x94, 0x95, 0x96, 0x97, 0x98,
            0x99, 0x9A, 0xA2, 0xA3, 0xA4, 0xA5, 0xA6, 0xA7,
            0xA8, 0xA9, 0xAA, 0xB2, 0xB3, 0xB4, 0xB5, 0xB6,
            0xB7, 0xB8, 0xB9, 0xBA, 0xC2, 0xC3, 0xC4, 0xC5,
            0xC6, 0xC7, 0xC8, 0xC9, 0xCA, 0xD2, 0xD3, 0xD4,
            0xD5, 0xD6, 0xD7, 0xD8, 0xD9, 0xDA, 0xE1, 0xE2,
            0xE3, 0xE4, 0xE5, 0xE6, 0xE7, 0xE8, 0xE9, 0xEA,
            0xF1, 0xF2, 0xF3, 0xF4, 0xF5, 0xF6, 0xF7, 0xF8,
            0xF9, 0xFA
    };

    private static final int[] MAX_CODE = new int[17];
    private static final int[] MIN_CODE = new int[17];
    private static final int[] VAL_PTR = new int[17];

    static {
        Arrays.fill(MAX_CODE, -1);
        int code = 0;
        int valIdx = 0;
        for (int len = 1; len <= 16; len++) {
            int count = AC_LUMINANCE_BITS[len - 1];
            if (count == 0) {
                MAX_CODE[len] = -1;
                code <<= 1;
                continue;
            }
            MIN_CODE[len] = code;
            VAL_PTR[len] = valIdx;
            valIdx += count;
            MAX_CODE[len] = code + count - 1;
            code = (code + count) << 1;
        }
    }

    private static final int[] PREFIX = buildPrefixTable();

    private MvsHuffmanDecoder() { }

    private static int[] buildPrefixTable() {
        int[] table = new int[256];
        for (int len = 1; len <= 8; len++) {
            for (int j = 0; j < AC_LUMINANCE_BITS[len - 1]; j++) {
                int base = (MIN_CODE[len] + j) << (8 - len);
                Arrays.fill(table, base, base + (1 << (8 - len)),
                        (len << 8) | AC_LUMINANCE_VALUES[VAL_PTR[len] + j]);
            }
        }
        return table;
    }

    public static int decodeSymbol(MvsBitStream bs) throws DecodeException {
        if (bs.remainingBits() >= 8) {
            int fast = PREFIX[bs.peekBits(8)];
            if (fast != 0) {
                bs.readBits(fast >>> 8);
                return fast & 255;
            }
        }
        return decodeLongSymbol(bs);
    }

    private static int decodeLongSymbol(MvsBitStream bs) throws DecodeException {
        int code = 0;
        for (int len = 1; len <= 16; len++) {
            code = (code << 1) | bs.readBit();
            int max = MAX_CODE[len];
            if (max >= 0 && code <= max) {
                int idx = VAL_PTR[len] + (code - MIN_CODE[len]);
                return AC_LUMINANCE_VALUES[idx];
            }
        }
        throw new DecodeException(DecodeException.Reason.INVALID_DATA, EncodingId.ARD_MVS,
                "Invalid MVS JPEG K.5 Huffman code (16 bits exhausted)");
    }

    /**
     * Decodes AC coefficients using JPEG K.5 Huffman table into {@code coeffs[offset + 1 .. offset + 63]}.
     * Preserves exact libjpeg/noVNC-ARD semantics when a run crosses {@code limit} or lands past 63.
     * Returns the last written AC index (zero for no AC), including a clamped overshoot.
     */
    public static int decodeHuffmanAC(MvsBitStream bs, short[] coeffs, int offset, int limit)
            throws DecodeException {
        int k = 0;
        int last = 0;
        while (k < limit) {
            int symbol = decodeSymbol(bs);
            int runLength = (symbol >>> 4) & 0x0f;
            int valueBits = symbol & 0x0f;

            if (valueBits == 0) {
                if (runLength != 15) break; // EOB
                k += 16; // ZRL: 16 zeros
                continue;
            }

            k += runLength;

            // Always consume value bits even if run crossed limit; positions past 63 clamp to 63.
            int raw = bs.readBits(valueBits);
            int value = raw < (1 << (valueBits - 1)) ? raw - (1 << valueBits) + 1 : raw;
            last = Math.min(k + 1, 63);
            coeffs[offset + last] = (short) value;
            k++;
        }
        return last;
    }
}
