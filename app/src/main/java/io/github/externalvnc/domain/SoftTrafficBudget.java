package io.github.externalvnc.domain;

import io.github.externalvnc.common.FrameRate;
import io.github.externalvnc.common.TrafficAction;
import io.github.externalvnc.common.TrafficEstimate;
import java.util.Arrays;
import java.util.concurrent.TimeUnit;

/** Owns the standard-RFB budget ceiling and the proposal that can change it. */
final class SoftTrafficBudget {
    private static final int[] RATES = FrameRate.values();
    private static final long RELEASE_NS = TimeUnit.SECONDS.toNanos(40);
    private static final long REFUSAL_NS = TimeUnit.SECONDS.toNanos(6);
    private TrafficAction planned = TrafficAction.none();
    private TrafficAction refused = TrafficAction.none();
    private int cap, previousCap, over, under;
    private long underSince;

    int cap() { return cap; }
    void plan(TrafficAction action) { planned = action; }
    void invalidate() { planned = TrafficAction.none(); }
    void resetRefusal() { refused = TrafficAction.none(); }
    void pause() { over = 0; }

    void clear() {
        cap = previousCap = 0;
        resetWindows();
        invalidate();
        resetRefusal();
    }

    TrafficAction eligible(TrafficAction candidate, long now) {
        boolean cooling = candidate.kind() == TrafficAction.Kind.ADJUST_FPS
                && refused.fromFps() == candidate.fromFps() && refused.toFps() == candidate.toFps()
                && now - refused.timestampNs() < REFUSAL_NS;
        return cooling ? TrafficAction.none() : candidate;
    }

    TrafficAction rejected(long token, long nowNs, TrafficAction previous) {
        if (token <= 0 || planned.token() != token) return previous;
        refused = planned.withResult(TrafficAction.Result.REJECTED, "request_rate_not_admitted", nowNs);
        invalidate();
        return refused;
    }

    TrafficAction applied(long token, int fps, long nowNs) {
        if (token <= 0 || planned.token() != token) return TrafficAction.none();
        TrafficAction action = planned;
        invalidate();
        if (fps <= 0 || fps >= action.fromFps()) return TrafficAction.none();
        previousCap = cap;
        cap = fps;
        resetWindows();
        return new TrafficAction(token, action.kind(), TrafficAction.Result.VERIFYING, action.detail(),
                action.fromFps(), fps, null, null, nowNs);
    }

    boolean rollback(long token, TrafficAction action, int effectiveFps) {
        if (token <= 0 || token != action.token() || effectiveFps < action.fromFps()) return false;
        cap = previousCap;
        return true;
    }

    boolean observe(TrafficEstimate traffic, double limit, int maximum, long now) {
        if (limit <= 0 || traffic == null || !traffic.isValidSample()) {
            resetWindows();
            return false;
        }
        double observed = traffic.estimatedMbPerMin();
        if (observed > limit) {
            under = 0;
            over = Math.min(2, over + 1);
            return over == 2;
        }
        over = 0;
        resetRefusal();
        if (cap > 0 && observed <= limit * .85) {
            if (under++ == 0) underSince = now;
            if (under >= 5 && now - underSince >= RELEASE_NS) {
                int next = nextCap(maximum);
                cap = next >= maximum ? 0 : next;
                under = 0;
            }
        } else {
            under = 0;
        }
        return false;
    }

    private int nextCap(int maximum) {
        int index = Arrays.binarySearch(RATES, FrameRate.normalize(cap));
        return Math.min(maximum, RATES[Math.min(index + 1, RATES.length - 1)]);
    }

    private void resetWindows() { over = under = 0; }
}
