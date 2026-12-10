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
    private int bytePos; // Next unread backing byte, not the logical bit position.
    private long word;
    private int available; // Valid bits left-aligned in word.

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
        this.word = 0L;
        this.available = 0;
    }

    public int remainingBits() {
        return ((length - bytePos) << 3) + available;
    }

    public int readBit() throws DecodeException {
        return readBits(1);
    }

    public int readBits(int count) throws DecodeException {
        int value = peekBits(count);
        word <<= count;
        available -= count;
        return value;
    }

    /** Non-consuming bounded lookahead for the short Huffman-code table. */
    int peekBits(int count) throws DecodeException {
        if (count < 0 || count > 31) {
            throw new DecodeException(DecodeException.Reason.INVALID_DATA, EncodingId.ARD_MVS,
                    "Invalid MVS bit read width=" + count);
        }
        if (count == 0) return 0;
        if (available < count) {
            if (count > remainingBits()) {
                throw new DecodeException(DecodeException.Reason.TRUNCATED_STREAM, EncodingId.ARD_MVS,
                        "MVS bitstream truncated while reading " + count + " bits");
            }
            refill();
        }
        return (int) (word >>> (64 - count));
    }

    /** Called only with fewer than 31 available bits. Four-byte refill fits without overflow. */
    private void refill() {
        int at = offset + bytePos;
        int tail = length - bytePos;
        if (tail >= 4) {
            long next = ((data[at] & 255L) << 24) | ((data[at + 1] & 255L) << 16)
                    | ((data[at + 2] & 255L) << 8) | (data[at + 3] & 255L);
            word |= next << (32 - available);
            available += 32;
            bytePos += 4;
            return;
        }
        for (int i = 0; i < tail; i++) {
            word |= (data[at + i] & 255L) << (56 - available);
            available += 8;
            bytePos++;
        }
    }

    int readLeadingOnes(int max) throws DecodeException {
        int total = 0;
        while (true) {
            if (available == 0) peekBits(1);
            int run = Math.min(Long.numberOfLeadingZeros(~word), available);
            if (run > max - total) {
                throw new DecodeException(DecodeException.Reason.INVALID_DATA, EncodingId.ARD_MVS,
                        "MVS Rice unary prefix exceeded limit");
            }
            total += run;
            if (run < available) {
                int consumed = run + 1;
                word <<= consumed;
                available -= consumed;
                return total;
            }
            word = 0L;
            available = 0;
        }
    }

    public int readByte() throws DecodeException {
        return readBits(8);
    }

    int readTileType() throws DecodeException {
        return readBits(2);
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
        int remBits = remainingBits() & 7;
        if (readBits(remBits) != 0) {
            throw new DecodeException(DecodeException.Reason.INVALID_DATA, EncodingId.ARD_MVS,
                    "Non-zero trailing padding bits after MVS " + section + " marker");
        }
        int trailingBytes = remainingBits() >>> 3;
        if (trailingBytes > MAX_ALIGNMENT_PADDING_BYTES) {
            throw new DecodeException(DecodeException.Reason.INVALID_DATA, EncodingId.ARD_MVS,
                    "Unexpected trailing bytes after MVS " + section + " marker count=" + trailingBytes);
        }
        for (int i = 0; i < trailingBytes; i++) {
            if (readByte() != 0) {
                throw new DecodeException(DecodeException.Reason.INVALID_DATA, EncodingId.ARD_MVS,
                        "Non-zero trailing alignment byte after MVS " + section + " marker");
            }
        }
    }
}
