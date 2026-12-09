package io.github.externalvnc.domain;

import io.github.externalvnc.common.InputSettings;
import io.github.externalvnc.common.TouchScrollDirection;
import org.junit.Test;
import static org.junit.Assert.*;

public class ScrollMotionTest {
    private final ScrollMotion motion = new ScrollMotion();
    private final InputSettings linear = new InputSettings(3, 3, 5, 8, true, false, TouchScrollDirection.NATURAL);

    @Test public void preciseWheelAccumulatesAndReversalClearsRemainder() {
        assertEquals(0, motion.wheel(.125f, 1, linear).count());
        assertEquals(1, motion.wheel(.125f, 2, linear).count());
        assertEquals(0, motion.wheel(0, 3, linear).count());
        var reverse = motion.wheel(-.125f, 4, linear);
        assertTrue(reverse.reversed());
        assertEquals(0, reverse.count());
        assertEquals(-1, motion.wheel(-.125f, 5, linear).count());
        assertEquals(25, motion.wheel(5f, 6, linear).count());
        assertEquals(0, motion.wheel(Float.NaN, 7, linear).count());
    }

    @Test public void keepsFullFastGestureVolumeAndUsesModeSpecificDirection() {
        assertEquals(-48, motion.touch(-180, 20, false, linear).count());
        assertEquals(-1, motion.touch(-4, 30, false, linear).count());
        motion.reset();
        assertEquals(0, motion.touch(-3, 40, false, linear).count());
        assertEquals(48, motion.touch(-180, 50, true, linear).count());
        motion.reset();
        assertEquals(48, motion.touch(-180, 60, false, linear.withDirection(TouchScrollDirection.TRADITIONAL)).count());
    }

    @Test public void extendedGainPreservesOldSettingsAndFractionalMotion() {
        var extended = new InputSettings(16, 16, 48, 48, false, false, TouchScrollDirection.NATURAL);
        assertEquals(48, motion.wheel(1, 10, extended).count());
        motion.reset();
        assertEquals(48, motion.touch(30, 20, false, extended).count());
        assertEquals(20f, new InputSettings(10, 10, 20, 20, false, false,
                TouchScrollDirection.NATURAL).wheelSpeed(), 0f);
        assertEquals(96f, new InputSettings(100, 100, 100, 100, false, false,
                TouchScrollDirection.NATURAL).wheelSpeed(), 0f);
        motion.reset();
        var faster = new InputSettings(16, 16, 96, 96, false, false, TouchScrollDirection.NATURAL);
        assertEquals(96, motion.wheel(1, 30, faster).count());
        motion.reset();
        assertEquals(96, motion.touch(30, 40, false, faster).count());
    }

    @Test public void accelerationUsesNativeSpeedAndResetsAfterPause() {
        assertEquals(5, motion.wheel(1, 10, InputSettings.DEFAULT).count());
        assertEquals(8, motion.wheel(1, 11, InputSettings.DEFAULT).count());
        assertEquals(5, motion.wheel(1, 125, InputSettings.DEFAULT).count());
        motion.reset();
        assertEquals(5, motion.wheel(1, 126, InputSettings.DEFAULT).count());
        assertEquals(5, motion.wheel(1, 126, InputSettings.DEFAULT).count());
    }
}
