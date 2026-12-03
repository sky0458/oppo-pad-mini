/*
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 *
 * Adapted from noVNC-ARD (ard/decoders/zlib-thousands.js)
 * Repository: https://github.com/peetinc/noVNC-ARD
 * Commit: d699293635083c9e0c30c8f9480993865653772a
 * Original Copyright (c) 2026 Peet, Inc.
 * Modifications Copyright (c) 2026 Contributors to oppo-pad-mini
 */
package io.github.externalvnc.repo.manager.rfb.codec.ard;

import io.github.externalvnc.repo.manager.rfb.FramebufferState;
import io.github.externalvnc.repo.manager.rfb.codec.DecodeContext;
import io.github.externalvnc.repo.manager.rfb.codec.DecodeException;
import io.github.externalvnc.repo.manager.rfb.codec.DecodeResult;
import io.github.externalvnc.repo.manager.rfb.codec.EncodingId;
import io.github.externalvnc.repo.manager.rfb.codec.PixelReader;
import io.github.externalvnc.repo.manager.rfb.codec.RectangleDecoder;
import io.github.externalvnc.repo.manager.rfb.codec.RectangleHeader;
import java.io.DataInputStream;
import java.io.IOException;
import java.util.zip.DataFormatException;
import java.util.zip.Inflater;

/**
 * Apple Remote Desktop / Screen Sharing ArdThousands (encoding 1002) decoder.
 * Wire payload is a 4-byte unsigned big-endian compressed length followed by persistent zlib
 * data expanding to big-endian 16-bit RGB555 pixels (2 bytes per pixel), independent of the
 * session's base RFB PixelFormat.
 */
public final class ArdThousandsDecoder implements RectangleDecoder {
    private static final long MAX_COMPRESSED_OVERHEAD = 65536L;

    private Inflater inflater;
    private byte[] compressedScratch = new byte[0];
    private byte[] decodedScratch = new byte[0];
    private final byte[] flushScratch = new byte[32];
    private boolean closed;

    @Override public int encodingId() { return EncodingId.ARD_THOUSANDS; }

    @Override public DecodeResult decode(DataInputStream in, RectangleHeader header, DecodeContext context)
            throws IOException {
        if (closed) throw new IllegalStateException("ArdThousandsDecoder is closed");
        context.validateBounds(header);
        FramebufferState framebuffer = context.framebuffer();
        int x = header.x(), y = header.y(), w = header.width(), h = header.height();
        long expectedBytesLong = (long) w * h * 2L;
        long maxCompressed = expectedBytesLong + MAX_COMPRESSED_OVERHEAD;
        if (expectedBytesLong <= 0 || expectedBytesLong > (long) FramebufferState.MAX_PIXELS * 2L
                || maxCompressed > Integer.MAX_VALUE) {
            throw new DecodeException(DecodeException.Reason.INVALID_LENGTH, EncodingId.ARD_THOUSANDS,
                    "ARD Thousands rectangle size overflow " + w + "x" + h);
        }

        long startNs = context.nowNanos();
        long compressedLenLong = Integer.toUnsignedLong(in.readInt());
        if (compressedLenLong < 1 || compressedLenLong > maxCompressed) {
            throw new DecodeException(DecodeException.Reason.INVALID_LENGTH, EncodingId.ARD_THOUSANDS,
                    "Invalid ARD Thousands compressed length=" + compressedLenLong);
        }
        int compressedLen = (int) compressedLenLong;
        if (compressedScratch.length < compressedLen) {
            compressedScratch = new byte[compressedLen];
        }
        in.readFully(compressedScratch, 0, compressedLen);
        long readDoneNs = context.nowNanos();

        int expectedBytes = (int) expectedBytesLong;
        if (decodedScratch.length < expectedBytes) {
            decodedScratch = new byte[expectedBytes];
        }
        if (inflater == null) {
            inflater = new Inflater();
        }
        if (!inflater.needsInput()) {
            throw new DecodeException(DecodeException.Reason.CORRUPT_STREAM, EncodingId.ARD_THOUSANDS,
                    "Previous ARD Thousands rectangle has trailing compressed input");
        }
        inflater.setInput(compressedScratch, 0, compressedLen);
        int length = 0;
        try {
            while (length < expectedBytes) {
                int count = inflater.inflate(decodedScratch, length, expectedBytes - length);
                if (count == 0) {
                    throw new DecodeException(DecodeException.Reason.TRUNCATED_STREAM, EncodingId.ARD_THOUSANDS,
                            "Truncated ARD Thousands zlib stream");
                }
                length += count;
            }
            while (!inflater.needsInput()) {
                int before = inflater.getRemaining();
                int count = inflater.inflate(flushScratch);
                if (count != 0) {
                    throw new DecodeException(DecodeException.Reason.INVALID_DATA, EncodingId.ARD_THOUSANDS,
                            "Extra decompressed ARD Thousands pixels");
                }
                if (!inflater.needsInput() && before == inflater.getRemaining()) {
                    throw new DecodeException(DecodeException.Reason.CORRUPT_STREAM, EncodingId.ARD_THOUSANDS,
                            "Invalid ARD Thousands zlib stream boundary");
                }
            }
        } catch (DataFormatException error) {
            throw new DecodeException(DecodeException.Reason.CORRUPT_STREAM, EncodingId.ARD_THOUSANDS,
                    "Invalid ARD Thousands zlib data", error);
        }

        int[] pixels = framebuffer.pixels();
        int fbWidth = framebuffer.width();
        int rowStride = w * 2;
        for (int row = 0; row < h; row++) {
            PixelReader.decodeRgb555BigEndianRow(decodedScratch, row * rowStride,
                    pixels, (y + row) * fbWidth + x, w);
        }
        long doneNs = context.nowNanos();
        framebuffer.markValid(x, y, w, h);
        return new DecodeResult(EncodingId.ARD_THOUSANDS, x, y, w, h, 4L + compressedLen,
                Math.max(0L, readDoneNs - startNs), Math.max(0L, doneNs - readDoneNs), expectedBytesLong);
    }

    @Override public void close() {
        if (closed) return;
        closed = true;
        if (inflater != null) {
            inflater.end();
            inflater = null;
        }
        compressedScratch = new byte[0];
        decodedScratch = new byte[0];
    }
}
