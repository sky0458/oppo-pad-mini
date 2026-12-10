package io.github.externalvnc.controller;

import android.view.InputDevice;
import android.view.MotionEvent;
import io.github.externalvnc.common.InputSource;
import java.util.ArrayList;
import java.util.List;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;
import org.robolectric.annotation.Implementation;
import org.robolectric.annotation.Implements;
import org.robolectric.shadows.ShadowMotionEvent;
import static org.junit.Assert.*;

@RunWith(RobolectricTestRunner.class)
public class PointerSamplesTest {
    private record Delta(InputSource source, float x, float y, long time) { }

    private final List<Delta> moves = new ArrayList<>();
    private final TouchGesture.Input receiver = new TouchGesture.Input() {
        @Override public void relative(InputSource source, float x, float y, long time) {
            moves.add(new Delta(source, x, y, time));
        }
        @Override public void absolute(int x, int y) { }
        @Override public void buttons(int mask) { }
        @Override public void click(int button) { }
        @Override public void wheel(float ticks, long time) { }
        @Override public void touchScroll(float dy, boolean direct, long time) { }
    };

    @Test @Config(shadows = HistoricalAxes.class)
    public void explicitRelativeAxesUseEachSampleEvenWhenCurrentDeltaIsZero() {
        MotionEvent move = event(InputDevice.SOURCE_MOUSE, 300, 400);
        move.addBatch(12, new MotionEvent.PointerCoords[]{coords(500, 600)}, 0);
        try {
            new PointerSamples().captured(move, receiver);
            assertEquals(List.of(new Delta(InputSource.CAPTURED_MOUSE, 2, -1, 10),
                    new Delta(InputSource.CAPTURED_MOUSE, 0, 0, 12)), moves);
        } finally {
            move.recycle();
        }
    }

    @Test public void capturedDeviceFallbackProvidesDeltasAndScreenFallbackProvidesDifferences() {
        MotionEvent captured = event(InputDevice.SOURCE_MOUSE_RELATIVE, 2, -1);
        captured.addBatch(12, new MotionEvent.PointerCoords[]{coords(5, 3)}, 0);
        MotionEvent screen = event(InputDevice.SOURCE_MOUSE, 2, -1);
        screen.addBatch(12, new MotionEvent.PointerCoords[]{coords(5, 3)}, 0);
        try {
            var samples = new PointerSamples();
            samples.captured(captured, receiver);
            samples.captured(screen, receiver);
            assertEquals(List.of(new Delta(InputSource.CAPTURED_MOUSE, 2, -1, 10),
                    new Delta(InputSource.CAPTURED_MOUSE, 5, 3, 12),
                    new Delta(InputSource.SCREEN_MOUSE, 3, 4, 12)), moves);
        } finally {
            captured.recycle();
            screen.recycle();
        }
    }

    private static MotionEvent event(int source, float x, float y) {
        var properties = new MotionEvent.PointerProperties();
        properties.id = 0;
        properties.toolType = MotionEvent.TOOL_TYPE_MOUSE;
        return MotionEvent.obtain(10, 10, MotionEvent.ACTION_MOVE, 1, new MotionEvent.PointerProperties[]{properties},
                new MotionEvent.PointerCoords[]{coords(x, y)}, 0, 0, 1, 1, 0, 0, source, 0);
    }

    private static MotionEvent.PointerCoords coords(float x, float y) {
        var coords = new MotionEvent.PointerCoords();
        coords.x = x;
        coords.y = y;
        return coords;
    }

    // Robolectric's synthetic packed coordinates do not retain these native relative axes.
    @Implements(MotionEvent.class)
    public static class HistoricalAxes extends ShadowMotionEvent {
        @Implementation protected float getHistoricalAxisValue(int axis, int position) {
            assertEquals(0, position);
            return switch (axis) {
                case MotionEvent.AXIS_RELATIVE_X -> 2;
                case MotionEvent.AXIS_RELATIVE_Y -> -1;
                default -> throw new AssertionError(axis);
            };
        }
    }
}
