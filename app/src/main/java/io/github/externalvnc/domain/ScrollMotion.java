package io.github.externalvnc.domain;

import io.github.externalvnc.common.InputSettings;
import io.github.externalvnc.common.TouchScrollDirection;

/** Converts native wheel ticks or two-finger displacement into signed whole RFB steps. */
public final class ScrollMotion {
    private static final double DP_PER_STEP = 30d;
    private int previousDirection;
    private long previousMs;
    private double fraction;

    public record Steps(int count, boolean reversed) { }
    private static final Steps NONE = new Steps(0, false);

    public Steps wheel(float ticks, long timeMs, InputSettings input) {
        return convert(ticks, timeMs, input.wheelSpeed(), input.scrollAcceleration(), .3f);
    }

    public Steps touch(float dyDp, long timeMs, boolean direct, InputSettings input) {
        double signed = !direct && input.direction() == TouchScrollDirection.NATURAL ? dyDp : -dyDp;
        return convert(signed / DP_PER_STEP, timeMs, input.touchScrollSpeed(), input.scrollAcceleration(), .09f);
    }

    private Steps convert(double amount, long timeMs, float gain, boolean accelerate, float fast) {
        if (!Double.isFinite(amount) || amount == 0) return NONE;
        int direction = amount > 0 ? 1 : -1;
        boolean reversed = previousDirection != 0 && direction != previousDirection;
        long elapsed = previousDirection == direction ? timeMs - previousMs : 0;
        if (reversed) fraction = 0;
        previousDirection = direction;
        previousMs = timeMs;
        if (accelerate && elapsed > 0 && elapsed <= 100) {
            double speed = Math.abs(amount) / (elapsed * fast);
            gain *= (float) (1d + Math.min(1d, speed) * .75d);
        }
        double effective = fraction + Math.abs(amount) * gain;
        double whole = Math.floor(effective);
        fraction = effective - whole;
        return new Steps(direction * (int) whole, reversed);
    }

    public void reset() {
        previousDirection = 0;
        previousMs = 0;
        fraction = 0;
    }
}
