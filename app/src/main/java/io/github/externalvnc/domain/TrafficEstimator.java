package io.github.externalvnc.domain;

import io.github.externalvnc.common.SessionMetrics;
import io.github.externalvnc.common.TrafficEstimate;
import java.util.ArrayDeque;
import java.util.HashSet;
import java.util.Set;
import java.util.concurrent.TimeUnit;

/**
 * Pure-Java traffic rate estimator and logical-session cumulative byte accumulator (FR-01, FR-02, FR-08).
 *
 * <p>Reuses {@link SessionMetrics}'s actual socket RX/TX byte counters and real monotonic sliding
 * window duration (never averaging per-bucket Mbps, never fabricating rates from FPS or framebuffer
 * dimensions). Each Transport epoch's final bytes are committed at most once within a bounded epoch
 * history and fenced by {@code logicalSessionId} so duplicate or stale disconnect callbacks never
 * double-count or leak across logical sessions.
 */
public final class TrafficEstimator {
    /** Minimum valid observation window before displaying an estimated per-minute rate (5 seconds). */
    public static final long MIN_SAMPLE_WINDOW_NS = TimeUnit.SECONDS.toNanos(5);
    /** Hard bound on retained epoch IDs for idempotency tracking across long reconnect sessions. */
    public static final int MAX_TRACKED_EPOCHS = 64;

    private long activeLogicalSessionId;
    private long committedRxBytes;
    private long committedTxBytes;
    private long evictedEpochCeiling;
    private final Set<Long> committedEpochs = new HashSet<>();
    private final ArrayDeque<Long> committedEpochOrder = new ArrayDeque<>(MAX_TRACKED_EPOCHS);

    /** Resets all logical-session cumulative traffic counters when a new logical session starts. */
    public synchronized void resetForNewLogicalSession() {
        resetForNewLogicalSession(activeLogicalSessionId + 1L);
    }

    /** Resets cumulative traffic counters and binds the estimator to a specific logical session ID. */
    public synchronized void resetForNewLogicalSession(long logicalSessionId) {
        activeLogicalSessionId = logicalSessionId;
        committedRxBytes = 0L;
        committedTxBytes = 0L;
        evictedEpochCeiling = 0L;
        committedEpochs.clear();
        committedEpochOrder.clear();
    }

    /**
     * Commits one Transport epoch's final RX/TX totals into logical-session cumulative totals.
     * Idempotent per epoch: repeated calls for the same epoch are safely ignored (UT-09).
     */
    public synchronized void commitTransportTotals(long epoch, long transportRxBytes, long transportTxBytes) {
        commitTransportTotals(activeLogicalSessionId, epoch, transportRxBytes, transportTxBytes);
    }

    /**
     * Commits one Transport epoch's final RX/TX totals, ignoring commits from stale logical sessions
     * or already-committed epochs (including epochs evicted below the bounded ring ceiling).
     */
    public synchronized void commitTransportTotals(long logicalSessionId, long epoch,
                                                   long transportRxBytes, long transportTxBytes) {
        if (logicalSessionId != activeLogicalSessionId || epoch <= 0L) return;
        if (isEpochCommitted(epoch)) return;
        committedEpochs.add(epoch);
        committedEpochOrder.addLast(epoch);
        while (committedEpochOrder.size() > MAX_TRACKED_EPOCHS) {
            long evicted = committedEpochOrder.removeFirst();
            committedEpochs.remove(evicted);
            if (evicted > evictedEpochCeiling) {
                evictedEpochCeiling = evicted;
            }
        }
        committedRxBytes += Math.max(0L, transportRxBytes);
        committedTxBytes += Math.max(0L, transportTxBytes);
    }

    private boolean isEpochCommitted(long epoch) {
        return epoch <= evictedEpochCeiling || committedEpochs.contains(epoch);
    }

    /**
     * Produces an immutable {@link TrafficEstimate} snapshot from the active transport's recent
     * sliding-window {@link SessionMetrics.Sample} and current transport cumulative socket bytes.
     */
    public synchronized TrafficEstimate estimate(boolean connected, long epoch,
                                                 SessionMetrics.Sample windowSample,
                                                 long currentTransportRxBytes,
                                                 long currentTransportTxBytes) {
        boolean alreadyCommitted = epoch > 0L && isEpochCommitted(epoch);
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
    public synchronized long activeLogicalSessionId() { return activeLogicalSessionId; }
    public synchronized int trackedEpochCount() { return committedEpochs.size(); }
}
