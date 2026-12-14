package io.github.externalvnc.repo.manager.rfb;

import java.util.concurrent.TimeUnit;

/** Reader-side hint for consecutive full-width bands. Learns on live commits without withholding them. */
final class FrameStripeGroup {
    static final long WINDOW_NS = 16_666_667L;
    private static final long RECENT_PAIR_NS = TimeUnit.MILLISECONDS.toNanos(250);
    private long deadline, lastPair;
    private int leadingBottom, bottom, pairedLeadingBottom;
    private boolean holding;

    enum Change {
        OBSERVED, STARTED, EXTENDED, COMPLETED, OTHER;

        boolean held() { return this == STARTED || this == EXTENDED; }
    }

    // Called only for a commit with real pixel damage. Quant and same-pixel
    // updates carry no coverage evidence and never close a stripe group.
    Change record(FrameUpdateEvidence.Band band, int height, long now) {
        expire(now);
        if (continues(band, height)) return advance(band.bottom(), height, now);
        if (leading(band, height)) return start(band.bottom(), now);
        if (holding) forgetCadence();
        clearGroup();
        return Change.OTHER;
    }

    private boolean continues(FrameUpdateEvidence.Band band, int height) {
        return band != null && deadline != 0 && band.top() == bottom && band.bottom() > bottom
                && band.bottom() <= height;
    }

    private Change advance(int next, int height, long now) {
        if (next == height) {
            lastPair = now;
            pairedLeadingBottom = leadingBottom;
            clearGroup();
            return Change.COMPLETED;
        }
        bottom = next;
        return holding ? Change.EXTENDED : Change.OBSERVED;
    }

    private Change start(int next, long now) {
        if (deadline == 0) {
            deadline = now + WINDOW_NS;
            // A full-width dirty area is not in itself evidence of a split frame.
            holding = next == pairedLeadingBottom && knownCadence(now);
        } else if (holding && next != leadingBottom) {
            forgetCadence();
            holding = false;
        }
        // A newer top can replace the observation, never extend its deadline.
        leadingBottom = next;
        bottom = next;
        return holding ? Change.STARTED : Change.OBSERVED;
    }

    private void expire(long now) {
        if (deadline == 0 || now < deadline) return;
        if (holding) forgetCadence();
        clearGroup();
    }

    private static boolean leading(FrameUpdateEvidence.Band band, int height) {
        return band != null && band.top() == 0 && height >= 240
                && band.bottom() >= height / 4 && band.bottom() <= height * 3 / 4;
    }

    private boolean knownCadence(long now) {
        return lastPair > 0 && now >= lastPair && now - lastPair <= RECENT_PAIR_NS;
    }

    boolean blocked(long now) { return holding && now < deadline; }

    long wakeAt() { return holding ? deadline : 0; }

    private void clearGroup() { deadline = 0; leadingBottom = 0; bottom = 0; holding = false; }

    private void forgetCadence() { lastPair = 0; pairedLeadingBottom = 0; }

    void reset() { clearGroup(); forgetCadence(); }
}
