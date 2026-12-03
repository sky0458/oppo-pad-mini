/*
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 *
 * Adapted from noVNC-ARD (ard/decoders/mvs-rice.js)
 * Repository: https://github.com/peetinc/noVNC-ARD
 * Commit: d699293635083c9e0c30c8f9480993865653772a
 * Original Copyright (c) 2026 Peet, Inc.
 * Modifications Copyright (c) 2026 Contributors to oppo-pad-mini
 */
package io.github.externalvnc.repo.manager.rfb.codec.ard.mvs;

import io.github.externalvnc.repo.manager.rfb.codec.DecodeException;
import io.github.externalvnc.repo.manager.rfb.codec.EncodingId;

/**
 * Apple ARD MVS Rice entropy coding: DC Rice, near-DC and standard AC Rice,
 * AC special codes (zero, EOB, skip runs, +/- quant step) and quantization step selection.
 */
public final class MvsRiceDecoder {
    /** Upper bound on unary leading 1-bits preventing integer shift overflow on malformed inputs. */
    private static final int MAX_LEADING_ONES = 8200;

    /** Reusable AC decode result avoiding per-coefficient heap allocation. */
    public static final class AcResult {
        public int value;
        public boolean eob;
        public int skip;
    }

    private MvsRiceDecoder() { }

    private static int readLeadingOnes(MvsBitStream bs) throws DecodeException {
        int count = 0;
        while (bs.readBit() == 1) {
            count++;
            if (count > MAX_LEADING_ONES) {
                throw new DecodeException(DecodeException.Reason.INVALID_DATA, EncodingId.ARD_MVS,
                        "MVS Rice unary prefix exceeded limit");
            }
        }
        return count;
    }

    /** Decodes a signed DC Rice value. */
    public static int decodeDCRice(MvsBitStream bs) throws DecodeException {
        int n = readLeadingOnes(bs);
        if (n == 0) {
            if (bs.readBit() == 0) return 0;
            return bs.readBit() != 0 ? -1 : 1;
        }
        if (n == 1) {
            int mag = 2 + bs.readBits(1);
            return bs.readBit() != 0 ? -mag : mag;
        }
        if (n == 2) {
            int mag = 4 + bs.readBits(2);
            return bs.readBit() != 0 ? -mag : mag;
        }
        int mag = ((n << 3) | bs.readBits(3)) - 16;
        return bs.readBit() != 0 ? -mag : mag;
    }

    /** Decodes a signed AC Rice value for zigzag positions 6..63. */
    public static int decodeACRiceStandard(MvsBitStream bs) throws DecodeException {
        int n = readLeadingOnes(bs);
        if (n == 0) {
            int mag = 2 + bs.readBits(1);
            return bs.readBit() != 0 ? -mag : mag;
        }
        if (n == 1) {
            int mag = 4 + bs.readBits(2);
            return bs.readBit() != 0 ? -mag : mag;
        }
        int mag = ((n << 3) | bs.readBits(3)) - 8;
        return bs.readBit() != 0 ? -mag : mag;
    }

    /** Decodes a signed AC Rice value for zigzag positions 1..5. */
    public static int decodeACRiceNearDC(MvsBitStream bs) throws DecodeException {
        int n = readLeadingOnes(bs);
        if (n <= 3) {
            int mag = 2 + (n << 2) + bs.readBits(2);
            return bs.readBit() != 0 ? -mag : mag;
        }
        int mag = 18 + ((n - 4) << 3) + bs.readBits(3);
        return bs.readBit() != 0 ? -mag : mag;
    }

    /** Selects the MVS AC quantization step for a zigzag position (1..63) and tile threshold. */
    public static int getQuantStep(int zigzagPos, int threshold) {
        if (zigzagPos <= 5) {
            if (threshold > 14) return 2;
            if (zigzagPos < threshold) return 8;
            return 16;
        }
        if (threshold > 14 && zigzagPos < threshold) return 2;
        if (threshold > 14) return 8;
        if (zigzagPos < threshold) return 8;
        return 16;
    }

    /** Decodes one Full-Update Y AC coefficient into the reusable result holder. */
    public static void decodeACCoefficient(MvsBitStream bs, int zigzagPos, int threshold, AcResult result)
            throws DecodeException {
        result.value = 0;
        result.eob = false;
        result.skip = 0;

        if (bs.readBit() == 1) {
            int raw = zigzagPos <= 5 ? decodeACRiceNearDC(bs) : decodeACRiceStandard(bs);
            result.value = raw * getQuantStep(zigzagPos, threshold);
            return;
        }

        int mode = bs.readBits(2);
        switch (mode) {
            case 0 -> result.value = 0;
            case 1 -> {
                if (bs.readBit() == 0) {
                    result.eob = true;
                } else {
                    int ext = bs.readBits(2);
                    if (ext < 3) {
                        result.skip = ext + 3; // 3, 4 or 5
                    } else {
                        int runLength = 6;
                        while (true) {
                            int chunk = bs.readBits(3);
                            runLength += chunk;
                            if (chunk < 7) break;
                            if (runLength + zigzagPos >= 64) break;
                        }
                        result.skip = runLength;
                    }
                }
            }
            case 2 -> result.value = getQuantStep(zigzagPos, threshold);
            case 3 -> result.value = -getQuantStep(zigzagPos, threshold);
            default -> throw new DecodeException(DecodeException.Reason.INVALID_DATA, EncodingId.ARD_MVS,
                    "Unexpected AC special mode=" + mode);
        }
    }
}
