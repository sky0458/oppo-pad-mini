package io.github.externalvnc.repo.manager.rfb;

import java.util.concurrent.TimeUnit;

/** Reader-side hint for consecutive full-width bands. Owns no pixels or queued frames. */
final class FrameStripeGroup {
    static final long WINDOW_NS = 16_666_667L;
    private static final long RECENT_PAIR_NS = TimeUnit.MILLISECONDS.toNanos(250);
    private long deadline, lastPair;
    private int bottom;
    private boolean confirmed;

    enum Change {
        STARTED, EXTENDED, COMPLETED, OTHER;

        boolean held() { return this == STARTED || this == EXTENDED; }
    }

    // Called only for a commit with real pixel damage. Quant and same-pixel
    // updates carry no coverage evidence and never close a stripe group.
    Change record(FrameUpdateEvidence.Band band, int height, long now) {
        if (deadline != 0 && !blocked(now)) clearGroup();
        if (band != null && deadline != 0 && band.top() == bottom
                && band.bottom() > bottom && band.bottom() <= height) {
            if (band.bottom() == height) {
                lastPair = now;
                clearGroup();
                return Change.COMPLETED;
            }
            bottom = band.bottom();
            return Change.EXTENDED;
        }
        if (leading(band, height)) {
            // A newer compatible top supersedes a confirmed incomplete frame.
            // Unconfirmed candidates share their first deadline.
            if (deadline == 0) {
                deadline = now + WINDOW_NS;
                confirmed = knownCadence(now);
            }
            bottom = band.bottom();
            return Change.STARTED;
        }
        clearGroup();
        return Change.OTHER;
    }

    private static boolean leading(FrameUpdateEvidence.Band band, int height) {
        return band != null && band.top() == 0 && height >= 240
                && band.bottom() >= height / 4 && band.bottom() <= height * 3 / 4;
    }

    private boolean knownCadence(long now) {
        return lastPair > 0 && now >= lastPair && now - lastPair <= RECENT_PAIR_NS;
    }

    boolean blocked(long now) { return deadline != 0 && (now < deadline || confirmed); }

    long wakeAt() { return confirmed ? 0 : deadline; }

    private void clearGroup() { deadline = 0; bottom = 0; confirmed = false; }

    void reset() { clearGroup(); lastPair = 0; }
}
