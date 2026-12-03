package io.github.externalvnc.domain;

import io.github.externalvnc.common.FrameRecoveryLevel;
import java.util.ArrayDeque;
import java.util.concurrent.TimeUnit;

/**
 * Pure-Java bounded budget for tiered automatic frame recovery (FR-09 §5.29–5.30).
 *
 * <p>Limits L1 (2 per fault), L2 (1 per fault), and L3 (2 per 60s window). Never resets merely on
 * reconnect; resets fault counters only after 60 seconds of continuous stable operation or a new
 * logical session.
 */
public final class FrameRecoveryBudget {
    public static final int MAX_L1_PER_FAULT = 2;
    public static final int MAX_L2_PER_FAULT = 1;
    public static final int MAX_L3_PER_WINDOW = 2;
    public static final long L3_WINDOW_NS = TimeUnit.SECONDS.toNanos(60);
    public static final long STABLE_RESET_NS = TimeUnit.SECONDS.toNanos(60);

    private int l1Attempts;
    private int l2Attempts;
    private final ArrayDeque<Long> l3Timestamps = new ArrayDeque<>(MAX_L3_PER_WINDOW + 1);

    public synchronized boolean canConsume(FrameRecoveryLevel level, long nowNs) {
        pruneL3(nowNs);
        return switch (level) {
            case L1_LOCAL_REDRAW -> l1Attempts < MAX_L1_PER_FAULT;
            case L2_LOCAL_SNAPSHOT -> l2Attempts < MAX_L2_PER_FAULT;
            case L3_REMOTE_REFRESH -> l3Timestamps.size() < MAX_L3_PER_WINDOW;
            case L4_RECONNECT_TRANSPORT, L5_ENCODING_FALLBACK -> true;
            case NONE -> false;
        };
    }

    /** Consumes one attempt for {@code level} and returns the 1-based attempt number, or 0 if exhausted. */
    public synchronized int consume(FrameRecoveryLevel level, long nowNs) {
        if (!canConsume(level, nowNs)) return 0;
        return switch (level) {
            case L1_LOCAL_REDRAW -> ++l1Attempts;
            case L2_LOCAL_SNAPSHOT -> ++l2Attempts;
            case L3_REMOTE_REFRESH -> {
                l3Timestamps.addLast(nowNs);
                yield l3Timestamps.size();
            }
            case L4_RECONNECT_TRANSPORT, L5_ENCODING_FALLBACK -> 1;
            case NONE -> 0;
        };
    }

    public synchronized int l1Attempts() { return l1Attempts; }
    public synchronized int l2Attempts() { return l2Attempts; }

    public synchronized int l3AttemptsInWindow(long nowNs) {
        pruneL3(nowNs);
        return l3Timestamps.size();
    }

    /** Resets per-fault L1/L2 counters once a fault is cleanly resolved (L3 sliding window remains bounded). */
    public synchronized void resetCurrentFault() {
        l1Attempts = 0;
        l2Attempts = 0;
    }

    /** Replenishes budgets after 60s of continuous healthy & synced operation. */
    public synchronized boolean onStableSince(long stableSinceNs, long nowNs) {
        if (stableSinceNs <= 0L || nowNs < stableSinceNs || nowNs - stableSinceNs < STABLE_RESET_NS) {
            return false;
        }
        boolean hadUsage = l1Attempts > 0 || l2Attempts > 0 || !l3Timestamps.isEmpty();
        l1Attempts = 0;
        l2Attempts = 0;
        l3Timestamps.clear();
        return hadUsage;
    }

    public synchronized void resetAll() {
        l1Attempts = 0;
        l2Attempts = 0;
        l3Timestamps.clear();
    }

    private void pruneL3(long nowNs) {
        while (!l3Timestamps.isEmpty() && nowNs - l3Timestamps.peekFirst() >= L3_WINDOW_NS) {
            l3Timestamps.removeFirst();
        }
    }
}
