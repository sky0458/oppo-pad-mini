package io.github.externalvnc.common;

import java.util.concurrent.TimeUnit;

/**
 * Thread-safe tracker for the currently active RFB rectangle's receive and decode progress (FR-03, FIX-05/06).
 *
 * <p>Updated on the reader thread at coarse chunk boundaries (≥32 KiB) with zero per-pixel allocation.
 * Distinguishes protocol rectangle payload consumption from socket-level reads (since BufferedInputStream
 * may read ahead) and separates legitimate slow large-frame reception from stalled micro-progress.
 */
public final class RectangleProgress {
    public static final long UNKNOWN_TOTAL = -1L;

    public record Snapshot(
            boolean active,
            int encodingId,
            int width,
            int height,
            long payloadTotalBytes,
            long payloadConsumedBytes,
            long decompressedBytes,
            long decodedUnits,
            long receiveStartNs,
            long lastReceiveProgressNs,
            long payloadCompletedNs,
            long decodeStartNs,
            long lastDecodeProgressNs,
            long capturedAtNs) {

        public Snapshot(boolean active, int encodingId, int width, int height,
                        long payloadTotalBytes, long payloadConsumedBytes,
                        long decompressedBytes, long decodedUnits,
                        long receiveStartNs, long lastReceiveProgressNs,
                        long decodeStartNs, long lastDecodeProgressNs, long capturedAtNs) {
            this(active, encodingId, width, height, payloadTotalBytes, payloadConsumedBytes,
                    decompressedBytes, decodedUnits, receiveStartNs, lastReceiveProgressNs,
                    0L, decodeStartNs, lastDecodeProgressNs, capturedAtNs);
        }

        public static Snapshot idle(long nowNs) {
            return new Snapshot(false, 0, 0, 0, UNKNOWN_TOTAL, 0L, 0L, 0L,
                    0L, 0L, 0L, 0L, 0L, nowNs);
        }

        public boolean payloadCompleted() {
            if (!active) return false;
            return payloadCompletedNs > 0L
                    || (payloadTotalBytes > 0L && payloadConsumedBytes >= payloadTotalBytes);
        }

        public long remainingBytes() {
            if (!active || payloadTotalBytes < 0L) return UNKNOWN_TOTAL;
            return Math.max(0L, payloadTotalBytes - payloadConsumedBytes);
        }

        public long receiveElapsedMs() {
            if (!active || receiveStartNs <= 0L) return -1L;
            long end = payloadCompletedNs > 0L ? payloadCompletedNs : capturedAtNs;
            if (end < receiveStartNs) return -1L;
            return TimeUnit.NANOSECONDS.toMillis(end - receiveStartNs);
        }

        /** Pure CPU decode elapsed time after payload reception completed (FR-10 / RT-25). */
        public long decodeElapsedMs() {
            if (!active || !payloadCompleted()) return -1L;
            long start = payloadCompletedNs > 0L ? payloadCompletedNs : decodeStartNs;
            if (start <= 0L || capturedAtNs < start) return -1L;
            return TimeUnit.NANOSECONDS.toMillis(capturedAtNs - start);
        }

        public long sinceLastReceiveProgressMs() {
            long ref = lastReceiveProgressNs > 0L ? lastReceiveProgressNs : receiveStartNs;
            if (!active || ref <= 0L || capturedAtNs < ref) return -1L;
            return TimeUnit.NANOSECONDS.toMillis(capturedAtNs - ref);
        }

        public long sinceLastDecodeProgressMs() {
            long ref = lastDecodeProgressNs > 0L ? lastDecodeProgressNs : decodeStartNs;
            if (!active || ref <= 0L || capturedAtNs < ref) return -1L;
            return TimeUnit.NANOSECONDS.toMillis(capturedAtNs - ref);
        }

        /**
         * Estimates remaining receive time in milliseconds only when the sample is valid
         * (known total length, ≥16 KiB consumed, and ≥250 ms elapsed). Returns -1 when unknown.
         */
        public long estimatedRemainingMs() {
            if (!active || payloadTotalBytes <= 0L) return -1L;
            long rem = remainingBytes();
            if (rem <= 0L) return 0L;
            if (payloadConsumedBytes < 16_384L || receiveStartNs <= 0L) return -1L;
            long elapsedNs = capturedAtNs - receiveStartNs;
            if (elapsedNs < 250_000_000L) return -1L;
            double bytesPerNs = (double) payloadConsumedBytes / (double) elapsedNs;
            if (bytesPerNs <= 0.0) return -1L;
            long etaNs = (long) Math.min(Long.MAX_VALUE / 2.0, rem / bytesPerNs);
            return TimeUnit.NANOSECONDS.toMillis(etaNs);
        }

        /**
         * Bounded slow-receive vs stall classifier (FIX-06): returns true when an active rectangle
         * has exceeded the hard maximum receive extension ceiling, made no payload/decode progress
         * for stallTimeoutNs, or sustained pathological micro-progress below minBytesPerSec.
         */
        public boolean isBoundedStalled(long stallTimeoutNs, long maxActiveExtensionNs, long minBytesPerSec) {
            if (!active || receiveStartNs <= 0L) return false;
            long totalElapsed = Math.max(0L, capturedAtNs - receiveStartNs);
            if (totalElapsed >= maxActiveExtensionNs) return true;
            long lastProgress = Math.max(Math.max(receiveStartNs, lastReceiveProgressNs), lastDecodeProgressNs);
            if (capturedAtNs - lastProgress >= stallTimeoutNs) return true;
            if (!payloadCompleted() && totalElapsed >= stallTimeoutNs && minBytesPerSec > 0L) {
                double bps = payloadConsumedBytes * 1_000_000_000.0 / (double) totalElapsed;
                if (bps < minBytesPerSec) return true;
            }
            return false;
        }
    }

    private boolean active;
    private int encodingId;
    private int width;
    private int height;
    private long payloadTotalBytes = UNKNOWN_TOTAL;
    private long payloadConsumedBytes;
    private long decompressedBytes;
    private long decodedUnits;
    private long receiveStartNs;
    private long lastReceiveProgressNs;
    private long payloadCompletedNs;
    private long decodeStartNs;
    private long lastDecodeProgressNs;

    public synchronized void start(int encodingId, int width, int height, long payloadTotalBytes, long nowNs) {
        this.active = true;
        this.encodingId = encodingId;
        this.width = Math.max(0, width);
        this.height = Math.max(0, height);
        this.payloadTotalBytes = payloadTotalBytes >= 0L ? payloadTotalBytes : UNKNOWN_TOTAL;
        this.payloadConsumedBytes = 0L;
        this.decompressedBytes = 0L;
        this.decodedUnits = 0L;
        this.receiveStartNs = nowNs;
        this.lastReceiveProgressNs = nowNs;
        this.payloadCompletedNs = 0L;
        this.decodeStartNs = 0L;
        this.lastDecodeProgressNs = 0L;
    }

    public synchronized void payloadConsumed(long totalConsumedBytes, long nowNs) {
        if (!active) return;
        if (totalConsumedBytes > this.payloadConsumedBytes) {
            this.payloadConsumedBytes = totalConsumedBytes;
            this.lastReceiveProgressNs = nowNs;
        }
        if (this.payloadTotalBytes > 0L && this.payloadConsumedBytes >= this.payloadTotalBytes
                && this.payloadCompletedNs == 0L) {
            this.payloadCompletedNs = nowNs;
        }
    }

    /** Explicitly marks socket payload reception complete so subsequent time counts purely as CPU decode. */
    public synchronized void markPayloadCompleted(long nowNs) {
        if (!active) return;
        if (this.payloadCompletedNs == 0L) {
            this.payloadCompletedNs = nowNs;
            if (this.lastReceiveProgressNs < nowNs) this.lastReceiveProgressNs = nowNs;
        }
    }

    public synchronized void decodeProgress(long totalDecompressedBytes, long totalDecodedUnits, long nowNs) {
        if (!active) return;
        if (this.decodeStartNs == 0L) this.decodeStartNs = nowNs;
        if (totalDecompressedBytes > this.decompressedBytes || totalDecodedUnits > this.decodedUnits) {
            if (totalDecompressedBytes > this.decompressedBytes) this.decompressedBytes = totalDecompressedBytes;
            if (totalDecodedUnits > this.decodedUnits) this.decodedUnits = totalDecodedUnits;
            this.lastDecodeProgressNs = nowNs;
        }
    }

    public synchronized void end() {
        this.active = false;
        this.encodingId = 0;
        this.width = 0;
        this.height = 0;
        this.payloadTotalBytes = UNKNOWN_TOTAL;
        this.payloadConsumedBytes = 0L;
        this.decompressedBytes = 0L;
        this.decodedUnits = 0L;
        this.receiveStartNs = 0L;
        this.lastReceiveProgressNs = 0L;
        this.payloadCompletedNs = 0L;
        this.decodeStartNs = 0L;
        this.lastDecodeProgressNs = 0L;
    }

    public synchronized Snapshot snapshot(long nowNs) {
        if (!active) return Snapshot.idle(nowNs);
        return new Snapshot(true, encodingId, width, height, payloadTotalBytes, payloadConsumedBytes,
                decompressedBytes, decodedUnits, receiveStartNs, lastReceiveProgressNs,
                payloadCompletedNs, decodeStartNs, lastDecodeProgressNs, nowNs);
    }
}
