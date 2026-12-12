package io.github.externalvnc.domain;

import io.github.externalvnc.domain.AdaptiveFrameRate.Window;

/** Absolute delivery proof for a Native local up-probe, not a lower-cost A/B
 * comparison. Variable source load cannot certify relief after a reduction. */
final class NativeCapacityProbe {
    private long last = -1;
    private int consecutive;

    void clear() { last = -1; consecutive = 0; }

    boolean observe(Window before, Window sample, int target, long start) {
        if (start <= last) return false;
        last = start;
        boolean safe = sample.nativeCapacity() && !sample.pressured()
                && before.hasSafeguards(sample) && !sample.regressed(before)
                && sample.workFps() >= target * .9 && sample.workFps() > before.workFps() + 1;
        consecutive = safe ? consecutive + 1 : 0;
        return consecutive >= 3;
    }
}
