package io.github.externalvnc.domain;

import io.github.externalvnc.common.InputSettings;
import io.github.externalvnc.common.InputSource;
import io.github.externalvnc.common.TouchScrollDirection;
import org.junit.Test;
import static org.junit.Assert.*;

public class RelativePointerTest {
    private final RelativePointer pointer = new RelativePointer();
    private final float[] sum = new float[2];
    private final RelativePointer.Move collect = (x, y) -> {
        sum[0] += x;
        sum[1] += y;
    };

    @Test public void capturedAndScreenMouseUseDistinctUnitsAndMatchingAxisGain() {
        move(InputSource.CAPTURED_MOUSE, 2, 2, 2, 1, InputSettings.DEFAULT);
        assertArrayEquals(new float[]{6, 6}, sum, 0);
        move(InputSource.SCREEN_MOUSE, 2, 2, 2, 2, InputSettings.DEFAULT);
        move(InputSource.SCREEN_MOUSE, 8, 8, 2, 3, InputSettings.DEFAULT);
        assertArrayEquals(new float[]{21, 21}, sum, 0);
    }

    @Test public void densityAndTouchAreaNormalizationPreserveDiagonalAndIndependentGain() {
        var input = new InputSettings(3, 4, 5, 8, false, false, TouchScrollDirection.NATURAL);
        pointer.move(InputSource.TOUCHPAD, 2, 2, 2, 450, 1, input, collect);
        pointer.move(InputSource.TOUCHPAD, 4, 4, 2, 1800, 2, input, collect);
        assertArrayEquals(new float[]{12, 12}, sum, 0);
        move(InputSource.CAPTURED_MOUSE, 2, -2, 2, 3, input);
        assertArrayEquals(new float[]{18, 6}, sum, 0);
    }

    @Test public void continuousBoundedAccelerationDependsOnSpeedAndResetsAfterPause() {
        assertEquals(1f, RelativePointer.accelerate(.1f, 1, 2.4f), 0);
        assertEquals(2.25f, RelativePointer.accelerate(10f, 1, 2.4f), .001f);
        assertEquals(RelativePointer.accelerate(1f, 1, 2.4f),
                RelativePointer.accelerate(8f, 8, 2.4f), .001f);
        assertTrue(Math.abs(RelativePointer.accelerate(1.001f, 1, 2.4f)
                - RelativePointer.accelerate(1f, 1, 2.4f)) < .01f);
        move(InputSource.TOUCHPAD, 4, 4, 1, 1, InputSettings.DEFAULT);
        move(InputSource.TOUCHPAD, 4, 4, 1, 2, InputSettings.DEFAULT);
        move(InputSource.TOUCHPAD, 4, 4, 1, 120, InputSettings.DEFAULT);
        pointer.reset();
        move(InputSource.TOUCHPAD, 4, 4, 1, 121, InputSettings.DEFAULT);
        assertArrayEquals(new float[]{63, 63}, sum, .001f);
        move(InputSource.CAPTURED_MOUSE, Float.NaN, 2, 1, 124, InputSettings.DEFAULT);
        move(InputSource.CAPTURED_MOUSE, 2, Float.POSITIVE_INFINITY, 1, 124, InputSettings.DEFAULT);
        move(InputSource.CAPTURED_MOUSE, 2, 2, 0, 124, InputSettings.DEFAULT);
        move(InputSource.CAPTURED_MOUSE, 2, 2, Float.NaN, 124, InputSettings.DEFAULT);
        assertArrayEquals(new float[]{63, 63}, sum, .001f);
    }

    private void move(InputSource source, float x, float y, float density, long time, InputSettings input) {
        pointer.move(source, x, y, density, 900, time, input, collect);
    }
}
