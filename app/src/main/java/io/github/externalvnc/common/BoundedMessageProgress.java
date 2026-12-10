package io.github.externalvnc.common;

import java.util.concurrent.TimeUnit;

/** Shared evidence predicate for bounded recovery response extensions, never a codec fallback trigger. */
public final class BoundedMessageProgress {
    public static final long STALL_NS = TimeUnit.SECONDS.toNanos(15);
    public static final long MAX_EXTENSION_NS = TimeUnit.SECONDS.toNanos(60);
    public static final long MIN_BYTES_PER_SEC = 512L;

    private BoundedMessageProgress() { }

    /**
     * The wire reader, Socket progress and rectangle decoder share the System.nanoTime clock.
     * Called on the existing watchdog, never per packet or rectangle.
     */
    public static boolean allowsTransportExtension(long now, long messageStart, long lastRead,
                                                    long readBlockedSince, RectangleProgress rectangles) {
        if (messageStart <= 0L) return false;
        return allowsExtension(now, messageStart, messageStart, lastRead, readBlockedSince,
                rectangles.snapshot(now), STALL_NS, MAX_EXTENSION_NS, MIN_BYTES_PER_SEC);
    }

    /** The earlier of recovery and message start anchors the hard ceiling. */
    public static boolean allowsExtension(long now, long messageStart, long recoveryStart, long lastRead,
                                          long readBlockedSince, RectangleProgress.Snapshot rectangle,
                                          long stallTimeout, long maxExtension, long minBytesPerSec) {
        long waitStarted = Math.min(recoveryStart, messageStart);
        if (messageStart <= 0L || now < messageStart || now - waitStarted >= maxExtension) return false;
        return hasRecentProgress(now, messageStart, lastRead, readBlockedSince, rectangle,
                stallTimeout, minBytesPerSec);
    }

    /** Recent progress and the absolute response-extension ceiling are separate facts.
     * A long but advancing message can be reported as slow without extending recovery forever. */
    public static boolean hasRecentProgress(long now, long messageStart, long lastRead,
                                            long readBlockedSince, RectangleProgress.Snapshot rectangle,
                                            long stallTimeout, long minBytesPerSec) {
        if (messageStart <= 0L || now < messageStart) return false;
        if (rectangle != null && rectangle.active()) {
            return !rectangle.isBoundedStalled(stallTimeout, Long.MAX_VALUE, minBytesPerSec);
        }
        // No rectangle evidence yet: a fresh message/read is enough for a bounded
        // header or buffered-decode grace; absence of a blocked read is not progress.
        long latest = Math.max(messageStart, Math.max(lastRead, readBlockedSince));
        return now - latest < stallTimeout;
    }
}
