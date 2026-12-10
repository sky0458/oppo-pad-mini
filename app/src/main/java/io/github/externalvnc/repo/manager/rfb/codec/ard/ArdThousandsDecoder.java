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
import io.github.externalvnc.repo.manager.rfb.codec.ZlibChunkedReader;
import java.io.DataInputStream;
import java.io.IOException;
import java.util.zip.DataFormatException;
import java.util.zip.Inflater;

/**
 * Apple Remote Desktop / Screen Sharing ArdThousands (encoding 1002) decoder.
 * Wire payload is a 4-byte unsigned big-endian compressed length followed by persistent zlib
 * data expanding to big-endian 16-bit RGB555 pixels (2 bytes per pixel), independent of the
 * session's base RFB PixelFormat. Uses bounded 32 KiB streaming buffers from DecodeContext
 * with a strictly private Inflater per transport.
 */
public final class ArdThousandsDecoder implements RectangleDecoder {
    private static final long MAX_COMPRESSED_OVERHEAD = 65536L;

    private Inflater inflater;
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
        long headerReadNs = Math.max(0L, context.nowNanos() - startNs);
        if (compressedLenLong < 1 || compressedLenLong > maxCompressed) {
            throw new DecodeException(DecodeException.Reason.INVALID_LENGTH, EncodingId.ARD_THOUSANDS,
                    "Invalid ARD Thousands compressed length=" + compressedLenLong);
        }
        if (inflater == null) {
            inflater = new Inflater();
        }
        ZlibChunkedReader stream = new ZlibChunkedReader(
                in, inflater, context, EncodingId.ARD_THOUSANDS, compressedLenLong,
                header.width(), header.height());

        int rowStride = w * 2;
        int rowsPerStrip = Math.max(1, Math.min(h, DecodeContext.STREAM_CHUNK_BYTES / rowStride));
        byte[] strip = context.stripBuffer(rowsPerStrip * rowStride);
        int[] pixels = framebuffer.pixels();
        int fbWidth = framebuffer.width();
        try {
            for (int row = 0; row < h; row += rowsPerStrip) {
                int count = Math.min(rowsPerStrip, h - row);
                stream.inflateFully(strip, count * rowStride);
                for (int r = 0; r < count; r++) {
                    PixelReader.decodeRgb555BigEndianRow(strip, r * rowStride,
                            pixels, (y + row + r) * fbWidth + x, w);
                }
            }
            stream.finishAndVerifyBoundary();
        } catch (DataFormatException error) {
            throw new DecodeException(DecodeException.Reason.CORRUPT_STREAM, EncodingId.ARD_THOUSANDS,
                    "Invalid ARD Thousands zlib data", error);
        }

        long doneNs = context.nowNanos();
        long readNs = headerReadNs + stream.readNs();
        long decodeNs = Math.max(0L, (doneNs - startNs) - readNs);
        framebuffer.markValid(x, y, w, h);
        return new DecodeResult(EncodingId.ARD_THOUSANDS, x, y, w, h, 4L + compressedLenLong,
                readNs, decodeNs, expectedBytesLong);
    }

    @Override public void close() {
        if (closed) return;
        closed = true;
        if (inflater != null) {
            inflater.end();
            inflater = null;
        }
    }
}
