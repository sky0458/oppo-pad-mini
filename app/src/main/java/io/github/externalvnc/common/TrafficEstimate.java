package io.github.externalvnc.common;

/**
 * Immutable snapshot of real-time estimated traffic consumption and logical-session cumulative
 * VNC socket bytes (FR-01, FR-02). Uses decimal SI units (1 KB = 1,000 B, 1 MB = 1,000,000 B,
 * 1 GB = 1,000 MB) and never represents disconnected or insufficient-sample states as zero traffic.
 */
public record TrafficEstimate(
        State state,
        long windowMs,
        long windowRxBytes,
        long windowTxBytes,
        double rxMbps,
        double txMbps,
        double estimatedMbPerMin,
        double estimatedMbPerHour,
        long sessionRxBytes,
        long sessionTxBytes) {

    public enum State {
        /** Less than 5 seconds of monotonic sample window available on the active transport. */
        COLLECTING,
        /** Valid sample window (>= 5s) on an active connected transport. */
        ACTIVE,
        /** Transport is disconnected, reconnecting, or failed; estimation is paused. */
        PAUSED
    }

    public static TrafficEstimate paused(long sessionRxBytes, long sessionTxBytes) {
        return new TrafficEstimate(State.PAUSED, 0L, 0L, 0L, -1.0, -1.0, -1.0, -1.0,
                Math.max(0L, sessionRxBytes), Math.max(0L, sessionTxBytes));
    }

    public static TrafficEstimate collecting(long windowMs, long windowRx, long windowTx,
                                             long sessionRxBytes, long sessionTxBytes) {
        return new TrafficEstimate(State.COLLECTING, Math.max(0L, windowMs),
                Math.max(0L, windowRx), Math.max(0L, windowTx), -1.0, -1.0, -1.0, -1.0,
                Math.max(0L, sessionRxBytes), Math.max(0L, sessionTxBytes));
    }

    public long sessionTotalBytes() {
        return sessionRxBytes + sessionTxBytes;
    }

    public long windowTotalBytes() {
        return windowRxBytes + windowTxBytes;
    }

    public boolean isValidSample() {
        return state == State.ACTIVE && estimatedMbPerMin >= 0.0;
    }

    public boolean isConfirmedZero() {
        return state == State.ACTIVE && windowTotalBytes() == 0L;
    }

    /** True when active traffic is strictly non-zero yet below 1 KB/min (0.001 MB/min). */
    public boolean isSubKilobytePerMin() {
        return state == State.ACTIVE && windowTotalBytes() > 0L && estimatedMbPerMin < 0.001;
    }
}
