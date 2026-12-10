/*
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 *
 * Adapted from noVNC-ARD (ard/decoders/mvs.js)
 * Repository: https://github.com/peetinc/noVNC-ARD
 * Commit: d699293635083c9e0c30c8f9480993865653772a
 * Original Copyright (c) 2026 Peet, Inc.
 * Modifications Copyright (c) 2026 Contributors to oppo-pad-mini
 */
package io.github.externalvnc.repo.manager.rfb.codec.ard.mvs;

import io.github.externalvnc.repo.manager.rfb.codec.DecodeContext;
import io.github.externalvnc.repo.manager.rfb.codec.DecodeException;
import io.github.externalvnc.repo.manager.rfb.codec.DecodeProgressObserver;
import io.github.externalvnc.repo.manager.rfb.codec.EncodingId;
import io.github.externalvnc.repo.manager.rfb.codec.RectangleHeader;
import java.io.DataInputStream;
import java.io.IOException;

/**
 * Reads framed Apple ARD MVS packets (4-byte unsigned big-endian PayloadLength + UpdateType + payload)
 * with strict per-rectangle payload caps and bounded reusable buffer retention.
 */
public final class MvsPacketReader {
    public static final int UPDATE_FULL = 0x00;
    public static final int UPDATE_PARTIAL = 0x01;
    public static final int UPDATE_QUANTIZATION = 0x02;

    public static final int MIN_PAYLOAD_CAP = 256 * 1024;          // 256 KiB
    public static final int MAX_PAYLOAD_CAP = 16 * 1024 * 1024;    // 16 MiB
    public static final int PAYLOAD_OVERHEAD = 64 * 1024;          // 64 KiB
    public static final int RETAIN_BUFFER_LIMIT = 1024 * 1024;     // 1 MiB

    /** Reusable packet view valid until the next readPacket() or trimAfterDecode(). */
    public static final class Packet {
        byte[] data;
        int length;
        int updateType;
        long wireBytes;

        public byte[] data() { return data; }
        public int length() { return length; }
        public int updateType() { return updateType; }
        public long wireBytes() { return wireBytes; }
    }

    private final Packet packet = new Packet();
    private byte[] buffer;

    /** Computes the dynamic upper bound on a single MVS payload for the given rectangle dimensions. */
    public static int maxPayloadBytes(int rectWidth, int rectHeight) {
        long pixels = (long) Math.max(0, rectWidth) * Math.max(0, rectHeight);
        long computed = pixels * 4L + PAYLOAD_OVERHEAD;
        if (computed < MIN_PAYLOAD_CAP) return MIN_PAYLOAD_CAP;
        if (computed > MAX_PAYLOAD_CAP) return MAX_PAYLOAD_CAP;
        return (int) computed;
    }

    public Packet readPacket(DataInputStream in, RectangleHeader header) throws IOException {
        return readPacket(in, header, null);
    }

    public Packet readPacket(DataInputStream in, RectangleHeader header, DecodeContext context) throws IOException {
        long unsignedLength = in.readInt() & 0xffffffffL;
        int cap = maxPayloadBytes(header.width(), header.height());
        if (unsignedLength == 0L || unsignedLength > cap) {
            throw new DecodeException(DecodeException.Reason.INVALID_LENGTH, EncodingId.ARD_MVS,
                    "Invalid MVS payload length=" + unsignedLength + " cap=" + cap
                            + " rect=" + header.width() + "x" + header.height());
        }
        int length = (int) unsignedLength;
        if (buffer == null || buffer.length < length) {
            int alloc = Math.max(length, 4096);
            buffer = new byte[alloc];
        }
        DecodeProgressObserver progress = context == null ? DecodeProgressObserver.NONE : context.progress();
        if (context != null) {
            progress.onRectangleStart(EncodingId.ARD_MVS, header.width(), header.height(),
                    length, context.nowNanos());
        }
        int offset = 0;
        while (offset < length) {
            int chunk = Math.min(DecodeContext.STREAM_CHUNK_BYTES, length - offset);
            in.readFully(buffer, offset, chunk);
            offset += chunk;
            if (context != null) {
                progress.onPayloadConsumed(offset, context.nowNanos());
            }
        }
        if (context != null) {
            progress.onPayloadCompleted(context.nowNanos());
        }

        int updateType = buffer[0] & 0xff;
        switch (updateType) {
            case UPDATE_QUANTIZATION -> {
                if (length != MvsQuantizationTables.QUANT_PACKET_LENGTH) {
                    throw new DecodeException(DecodeException.Reason.INVALID_LENGTH, EncodingId.ARD_MVS,
                            "MVS quantization packet must be 129 bytes, got " + length);
                }
            }
            case UPDATE_FULL -> {
                if (length < 8) {
                    throw new DecodeException(DecodeException.Reason.INVALID_LENGTH, EncodingId.ARD_MVS,
                            "MVS full update packet too short: " + length);
                }
            }
            case UPDATE_PARTIAL -> {
                if (length < 6) {
                    throw new DecodeException(DecodeException.Reason.INVALID_LENGTH, EncodingId.ARD_MVS,
                            "MVS partial update packet too short: " + length);
                }
            }
            default -> throw new DecodeException(DecodeException.Reason.INVALID_DATA, EncodingId.ARD_MVS,
                    "Unknown MVS update type 0x" + Integer.toHexString(updateType));
        }

        packet.data = buffer;
        packet.length = length;
        packet.updateType = updateType;
        packet.wireBytes = 4L + length;
        return packet;
    }

    /** Shrinks the reusable working buffer after a transient multi-megabyte packet spike. */
    public void trimAfterDecode() {
        if (buffer != null && buffer.length > RETAIN_BUFFER_LIMIT) {
            buffer = null;
            packet.data = null;
        }
    }

    public int retainedBufferBytes() {
        return buffer == null ? 0 : buffer.length;
    }

    public void release() {
        buffer = null;
        packet.data = null;
        packet.length = 0;
    }
}
