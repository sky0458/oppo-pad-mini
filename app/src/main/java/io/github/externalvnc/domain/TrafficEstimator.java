package io.github.externalvnc.domain;

import io.github.externalvnc.common.SessionMetrics;
import io.github.externalvnc.common.TrafficEstimate;
import java.util.HashSet;
import java.util.Set;
import java.util.concurrent.TimeUnit;

/**
 * Pure-Java traffic rate estimator and logical-session cumulative byte accumulator (FR-01, FR-02).
 *
 * <p>Reuses {@link SessionMetrics}'s actual socket RX/TX byte counters and real monotonic sliding
 * window duration (never averaging per-bucket Mbps, never fabricating rates from FPS or framebuffer
 * dimensions). Each Transport epoch's final bytes are committed at most once so duplicate disconnect
 * or reconnect callbacks never double-count cumulative session traffic.
 */
public final class TrafficEstimator {
    /** Minimum valid observation window before displaying an estimated per-minute rate (5 seconds). */
    public static final long MIN_SAMPLE_WINDOW_NS = TimeUnit.SECONDS.toNanos(5);

    private long committedRxBytes;
    private long committedTxBytes;
    private final Set<Long> committedEpochs = new HashSet<>();

    /** Resets all logical-session cumulative traffic counters when a new logical session starts. */
    public synchronized void resetForNewLogicalSession() {
        committedRxBytes = 0L;
        committedTxBytes = 0L;
        committedEpochs.clear();
    }

    /**
     * Commits one Transport epoch's final RX/TX totals into logical-session cumulative totals.
     * Idempotent per epoch: repeated calls for the same epoch are safely ignored (UT-09).
     */
    public synchronized void commitTransportTotals(long epoch, long transportRxBytes, long transportTxBytes) {
        if (epoch <= 0L) return;
        if (!committedEpochs.add(epoch)) return;
        committedRxBytes += Math.max(0L, transportRxBytes);
        committedTxBytes += Math.max(0L, transportTxBytes);
    }

    /**
     * Produces an immutable {@link TrafficEstimate} snapshot from the active transport's recent
     * sliding-window {@link SessionMetrics.Sample} and current transport cumulative socket bytes.
     */
    public synchronized TrafficEstimate estimate(boolean connected, long epoch,
                                                 SessionMetrics.Sample windowSample,
                                                 long currentTransportRxBytes,
                                                 long currentTransportTxBytes) {
        boolean alreadyCommitted = epoch > 0L && committedEpochs.contains(epoch);
        long activeRx = alreadyCommitted ? 0L : Math.max(0L, currentTransportRxBytes);
        long activeTx = alreadyCommitted ? 0L : Math.max(0L, currentTransportTxBytes);
        long totalSessionRx = committedRxBytes + activeRx;
        long totalSessionTx = committedTxBytes + activeTx;

        if (!connected) {
            return TrafficEstimate.paused(totalSessionRx, totalSessionTx);
        }
        if (windowSample == null || windowSample.elapsedNs() < MIN_SAMPLE_WINDOW_NS) {
            long winMs = windowSample == null ? 0L
                    : TimeUnit.NANOSECONDS.toMillis(Math.max(0L, windowSample.elapsedNs()));
            long winRx = windowSample == null ? 0L : Math.max(0L, windowSample.rxBytes());
            long winTx = windowSample == null ? 0L : Math.max(0L, windowSample.txBytes());
            return TrafficEstimate.collecting(winMs, winRx, winTx, totalSessionRx, totalSessionTx);
        }

        long winRx = Math.max(0L, windowSample.rxBytes());
        long winTx = Math.max(0L, windowSample.txBytes());
        long totalWindowBytes = winRx + winTx;
        long elapsedNs = windowSample.elapsedNs();
        double elapsedSec = elapsedNs / 1_000_000_000.0;

        // Decimal SI units: 1 MB = 1,000,000 bytes; 1 Mbps = 1,000,000 bits/s = 125,000 B/s = 7.5 MB/min.
        double rxMbps = (winRx * 8.0) / (elapsedSec * 1_000_000.0);
        double txMbps = (winTx * 8.0) / (elapsedSec * 1_000_000.0);
        double bytesPerSecond = totalWindowBytes / elapsedSec;
        double estMbPerMin = (bytesPerSecond * 60.0) / 1_000_000.0;
        double estMbPerHour = estMbPerMin * 60.0;

        return new TrafficEstimate(
                TrafficEstimate.State.ACTIVE,
                TimeUnit.NANOSECONDS.toMillis(elapsedNs),
                winRx,
                winTx,
                rxMbps,
                txMbps,
                estMbPerMin,
                estMbPerHour,
                totalSessionRx,
                totalSessionTx);
    }

    public synchronized long committedRxBytes() { return committedRxBytes; }
    public synchronized long committedTxBytes() { return committedTxBytes; }
}
