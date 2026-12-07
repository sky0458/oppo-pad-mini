package io.github.externalvnc.repo.manager.rfb.codec;

import java.io.DataInputStream;
import java.io.IOException;
import java.util.zip.DataFormatException;
import java.util.zip.Inflater;

/**
 * Streams a length-prefixed zlib payload into a decoder's private persistent Inflater using
 * fixed 32 KiB compressed input chunks from DecodeContext, avoiding full-rectangle compressed
 * and decompressed scratch allocations while preserving strict boundary verification.
 */
public final class ZlibChunkedReader {
    private final DataInputStream in;
    private final ZlibInflateAccess inflater;
    private final DecodeContext context;
    private final int encodingId;
    private final byte[] compressedChunk;
    private final byte[] flushScratch;
    private final long totalCompressed;
    private long remainingCompressed;
    private long consumedCompressed;
    private long readNs;
    private long totalInflated;
    private long nextInflateReport = DecodeContext.STREAM_CHUNK_BYTES;

    public ZlibChunkedReader(DataInputStream in, Inflater inflater, DecodeContext context,
                             int encodingId, long compressedLength) throws DecodeException {
        this(in, inflater, context, encodingId, compressedLength, 0, 0);
    }

    public ZlibChunkedReader(DataInputStream in, Inflater inflater, DecodeContext context,
                             int encodingId, long compressedLength, int rectWidth, int rectHeight)
            throws DecodeException {
        this(in, new ZlibInflateAccess.Java(inflater), context, encodingId, compressedLength, rectWidth, rectHeight);
    }

    ZlibChunkedReader(DataInputStream in, ZlibInflateAccess inflater, DecodeContext context,
                      int encodingId, long compressedLength, int rectWidth, int rectHeight) throws DecodeException {
        if (!inflater.needsInput()) {
            throw new DecodeException(DecodeException.Reason.CORRUPT_STREAM, encodingId,
                    "Previous rectangle has trailing compressed input");
        }
        this.in = in;
        this.inflater = inflater;
        this.context = context;
        this.encodingId = encodingId;
        this.compressedChunk = context.compressedChunk();
        this.flushScratch = context.flushScratch();
        this.totalCompressed = compressedLength;
        this.remainingCompressed = compressedLength;
        context.progress().onRectangleStart(encodingId, rectWidth, rectHeight,
                compressedLength, context.nowNanos());
    }

    /**
     * Inflates at least one byte into dest[off..off+len), reading additional 32 KiB compressed
     * chunks on demand. Enforces maxInflatedBytes when positive and guards against zero-progress loops.
     */
    public int inflateSome(byte[] dest, int off, int len, long maxInflatedBytes)
            throws IOException, DataFormatException {
        int idleSpins = 0;
        while (true) {
            int beforeRemaining = inflater.getRemaining();
            int count = inflater.inflate(dest, off, len);
            if (count > 0) {
                totalInflated += count;
                if (maxInflatedBytes > 0 && totalInflated > maxInflatedBytes) {
                    throw new DecodeException(DecodeException.Reason.INVALID_LENGTH, encodingId,
                            "Decompressed stream exceeded bound=" + maxInflatedBytes);
                }
                if (totalInflated >= nextInflateReport) {
                    context.progress().onDecodeProgress(totalInflated, totalInflated, context.nowNanos());
                    nextInflateReport = totalInflated + DecodeContext.STREAM_CHUNK_BYTES;
                }
                return count;
            }
            if (inflater.needsDictionary()) {
                throw new DecodeException(DecodeException.Reason.CORRUPT_STREAM, encodingId,
                        "Unexpected zlib preset dictionary");
            }
            if (inflater.finished()) {
                throw new DecodeException(DecodeException.Reason.TRUNCATED_STREAM, encodingId,
                        "Zlib stream ended before rectangle completed");
            }
            if (inflater.needsInput()) {
                if (remainingCompressed > 0) {
                    feedNextChunk();
                    idleSpins = 0;
                    continue;
                }
                throw new DecodeException(DecodeException.Reason.TRUNCATED_STREAM, encodingId,
                        "Truncated or invalid compressed stream");
            }
            if (beforeRemaining == inflater.getRemaining()) {
                if (++idleSpins > 2) {
                    throw new DecodeException(DecodeException.Reason.CORRUPT_STREAM, encodingId,
                            "No-progress compressed stream while inflating");
                }
            } else {
                idleSpins = 0;
            }
        }
    }

    /** Inflates exactly len bytes into dest[0..len). */
    public void inflateFully(byte[] dest, int len) throws IOException, DataFormatException {
        int filled = 0;
        while (filled < len) {
            filled += inflateSome(dest, filled, len - filled, 0L);
        }
    }

    /**
     * Drains any remaining compressed bytes (such as the trailing zlib SYNC_FLUSH marker) and
     * ALWAYS probes the Inflater even when needsInput() is true to guarantee zero pending
     * internal output remains after the rectangle boundary.
     */
    public void finishAndVerifyBoundary() throws IOException, DataFormatException {
        int idleSpins = 0;
        while (true) {
            int beforeRemaining = inflater.getRemaining();
            int count = inflater.inflate(flushScratch);
            if (count > 0) {
                throw new DecodeException(DecodeException.Reason.INVALID_DATA, encodingId,
                        "Extra decompressed data after rectangle boundary");
            }
            if (inflater.needsDictionary()) {
                throw new DecodeException(DecodeException.Reason.CORRUPT_STREAM, encodingId,
                        "Unexpected zlib preset dictionary");
            }
            if (inflater.finished()) {
                if (remainingCompressed > 0 || !inflater.needsInput()) {
                    throw new DecodeException(DecodeException.Reason.CORRUPT_STREAM, encodingId,
                            "Trailing compressed bytes after finished zlib stream");
                }
                context.progress().onDecodeProgress(totalInflated, totalInflated, context.nowNanos());
                return;
            }
            if (inflater.needsInput()) {
                if (remainingCompressed > 0) {
                    feedNextChunk();
                    idleSpins = 0;
                    continue;
                }
                // All compressed input for this rectangle is consumed and Inflater produced 0 bytes.
                context.progress().onDecodeProgress(totalInflated, totalInflated, context.nowNanos());
                return;
            }
            if (beforeRemaining == inflater.getRemaining()) {
                if (++idleSpins > 2) {
                    throw new DecodeException(DecodeException.Reason.CORRUPT_STREAM, encodingId,
                            "No-progress zlib stream boundary");
                }
            } else {
                idleSpins = 0;
            }
        }
    }

    private void feedNextChunk() throws IOException {
        int chunk = (int) Math.min(remainingCompressed, compressedChunk.length);
        long r0 = context.nowNanos();
        in.readFully(compressedChunk, 0, chunk);
        long r1 = context.nowNanos();
        readNs += Math.max(0L, r1 - r0);
        remainingCompressed -= chunk;
        consumedCompressed += chunk;
        context.progress().onPayloadConsumed(consumedCompressed, r1);
        if (remainingCompressed == 0L) {
            context.progress().onPayloadCompleted(r1);
        }
        inflater.setInput(compressedChunk, 0, chunk);
    }

    public long totalCompressed() { return totalCompressed; }
    public long readNs() { return readNs; }
    public long totalInflated() { return totalInflated; }
}
