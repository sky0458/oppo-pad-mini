/*
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 *
 * Adapted from noVNC-ARD (ard/decoders/mvs-bitstream.js)
 * Repository: https://github.com/peetinc/noVNC-ARD
 * Commit: d699293635083c9e0c30c8f9480993865653772a
 * Original Copyright (c) 2026 Peet, Inc.
 * Modifications Copyright (c) 2026 Contributors to oppo-pad-mini
 */
package io.github.externalvnc.repo.manager.rfb.codec.ard.mvs;

import io.github.externalvnc.repo.manager.rfb.codec.DecodeException;
import io.github.externalvnc.repo.manager.rfb.codec.EncodingId;

/**
 * Reusable MSB-first bounded bitstream reader for Apple ARD MVS packets.
 * Throws DecodeException on any out-of-bounds read, end-marker mismatch or invalid trailing bytes.
 */
public final class MvsBitStream {
    /** Maximum 0x00 trailing alignment bytes permitted after an unaligned MVS end marker. */
    public static final int MAX_ALIGNMENT_PADDING_BYTES = 3;

    private byte[] data;
    private int offset;
    private int length;
    private int bytePos;
    private int bitPos; // 0 = MSB, 7 = LSB

    public MvsBitStream() {
        this.data = new byte[0];
    }

    public MvsBitStream(byte[] data, int offset, int length) throws DecodeException {
        reset(data, offset, length);
    }

    /** Rebinds this reader to a byte slice without allocating a new reader instance. */
    public void reset(byte[] data, int offset, int length) throws DecodeException {
        if (data == null || offset < 0 || length < 0 || offset > data.length || length > data.length - offset) {
            throw new DecodeException(DecodeException.Reason.INVALID_BOUNDS, EncodingId.ARD_MVS,
                    "Invalid MVS bitstream slice offset=" + offset + " length=" + length);
        }
        this.data = data;
        this.offset = offset;
        this.length = length;
        this.bytePos = 0;
        this.bitPos = 0;
    }

    public int remainingBits() {
        return ((length - bytePos) << 3) - bitPos;
    }

    public int readBit() throws DecodeException {
        if (bytePos >= length) {
            throw new DecodeException(DecodeException.Reason.TRUNCATED_STREAM, EncodingId.ARD_MVS,
                    "MVS bitstream read past end");
        }
        int bit = (data[offset + bytePos] >>> (7 - bitPos)) & 1;
        bitPos++;
        if (bitPos == 8) {
            bitPos = 0;
            bytePos++;
        }
        return bit;
    }

    public int readBits(int count) throws DecodeException {
        if (count < 0 || count > 31) {
            throw new DecodeException(DecodeException.Reason.INVALID_DATA, EncodingId.ARD_MVS,
                    "Invalid MVS bit read width=" + count);
        }
        if (count == 0) return 0;
        int avail = 8 - bitPos;
        if (count <= avail) {
            if (bytePos >= length) {
                throw new DecodeException(DecodeException.Reason.TRUNCATED_STREAM, EncodingId.ARD_MVS,
                        "MVS bitstream truncated while reading " + count + " bits");
            }
            int shift = avail - count;
            int value = ((data[offset + bytePos] & 0xff) >>> shift) & ((1 << count) - 1);
            bitPos += count;
            if (bitPos == 8) {
                bitPos = 0;
                bytePos++;
            }
            return value;
        }
        if (count > remainingBits()) {
            throw new DecodeException(DecodeException.Reason.TRUNCATED_STREAM, EncodingId.ARD_MVS,
                    "MVS bitstream truncated while reading " + count + " bits");
        }
        int value = 0;
        int remaining = count;
        while (remaining > 0) {
            int curAvail = 8 - bitPos;
            int take = Math.min(remaining, curAvail);
            int cur = data[offset + bytePos] & 0xff;
            int shift = curAvail - take;
            int mask = (1 << take) - 1;
            value = (value << take) | ((cur >>> shift) & mask);
            bitPos += take;
            if (bitPos == 8) {
                bitPos = 0;
                bytePos++;
            }
            remaining -= take;
        }
        return value;
    }

    public int readByte() throws DecodeException {
        return readBits(8);
    }

    int readTileType() throws DecodeException {
        int next = bitPos + 2;
        if (next > 8 || bytePos >= length) return readBits(2);
        int type = (data[offset + bytePos] >>> (8 - next)) & 3;
        bytePos += next >>> 3;
        bitPos = next & 7;
        return type;
    }

    /**
     * Reads and validates a 1-byte unaligned end marker (Full Update header/body 'm' = 0x6d)
     * followed by zero padding bits to the byte boundary and at most 3 trailing 0x00 alignment bytes.
     */
    public void verifyEndMarker(int expectedByte, String section) throws DecodeException {
        int actual = readByte();
        if (actual != expectedByte) {
            throw new DecodeException(DecodeException.Reason.INVALID_DATA, EncodingId.ARD_MVS,
                    "MVS " + section + " end marker mismatch: expected 0x"
                            + Integer.toHexString(expectedByte) + " got 0x" + Integer.toHexString(actual));
        }
        verifyTrailingPadding(section);
    }

    /**
     * Reads and validates a 3-byte unaligned end marker (Partial Update "mvs" = 0x6d 0x76 0x73)
     * followed by zero padding bits to the byte boundary and at most 3 trailing 0x00 alignment bytes.
     */
    public void verifyEndMarker3(int b0, int b1, int b2, String section) throws DecodeException {
        int a0 = readByte();
        int a1 = readByte();
        int a2 = readByte();
        if (a0 != b0 || a1 != b1 || a2 != b2) {
            throw new DecodeException(DecodeException.Reason.INVALID_DATA, EncodingId.ARD_MVS,
                    "MVS " + section + " end marker mismatch: got 0x"
                            + Integer.toHexString(a0) + " 0x" + Integer.toHexString(a1)
                            + " 0x" + Integer.toHexString(a2));
        }
        verifyTrailingPadding(section);
    }

    private void verifyTrailingPadding(String section) throws DecodeException {
        if (bitPos != 0) {
            int remBits = 8 - bitPos;
            int pad = readBits(remBits);
            if (pad != 0) {
                throw new DecodeException(DecodeException.Reason.INVALID_DATA, EncodingId.ARD_MVS,
                        "Non-zero trailing padding bits after MVS " + section + " marker");
            }
        }
        int trailingBytes = length - bytePos;
        if (trailingBytes > MAX_ALIGNMENT_PADDING_BYTES) {
            throw new DecodeException(DecodeException.Reason.INVALID_DATA, EncodingId.ARD_MVS,
                    "Unexpected trailing bytes after MVS " + section + " marker count=" + trailingBytes);
        }
        for (int i = bytePos; i < length; i++) {
            if (data[offset + i] != 0) {
                throw new DecodeException(DecodeException.Reason.INVALID_DATA, EncodingId.ARD_MVS,
                        "Non-zero trailing alignment byte after MVS " + section + " marker");
            }
        }
        bytePos = length;
        bitPos = 0;
    }
}
