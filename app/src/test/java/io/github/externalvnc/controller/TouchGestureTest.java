package io.github.externalvnc.controller;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import org.junit.Test;
import io.github.externalvnc.common.DesktopViewport;
import io.github.externalvnc.common.InputSource;
import static org.junit.Assert.*;

public class TouchGestureTest implements TouchGesture.Input {
    private final List<String> events = new ArrayList<>();
    private final TouchGesture gesture = new TouchGesture(this, 5);
    private final DesktopViewport viewport = new DesktopViewport(100, 50, 100, 100, 0, 0, 0, 0, 0);

    @Override public void absolute(int x, int y) { events.add("at " + x + "," + y); }
    @Override public void relative(InputSource source, float dx, float dy, long timeMs) { events.add("move " + dx + "," + dy); }
    @Override public void buttons(int mask) { events.add("buttons " + mask); }
    @Override public void click(int button) { events.add("click " + button); }
    @Override public void wheel(float ticks, long timeMs) { events.add("wheel " + ticks); }
    @Override public void touchScroll(float dy, boolean direct, long timeMs) {
        events.add("scroll " + direct + " " + dy);
    }

    @Test public void directTapAndRightClickOnlyFireOnceAtTouchLocation() {
        assertTrue(gesture.down(20, 30, true, viewport));
        gesture.up(20, 30, 80);
        gesture.down(80, 60, true, viewport);
        assertTrue(gesture.longPress());
        assertFalse(gesture.longPress());
        gesture.up(80, 60, 800);
        assertEquals(Arrays.asList("at 20,5", "click 1", "at 80,35", "click 4"), events);
    }

    @Test public void dragStartsAtOriginClampsToVisibleEdgeAndReleasesOnCancel() {
        gesture.down(20, 30, true, viewport);
        gesture.move(80, 110);
        assertFalse(gesture.longPress());
        gesture.cancel();
        gesture.up(80, 110, 200);
        assertEquals(Arrays.asList("at 20,5", "buttons 1", "at 80,49", "buttons 0"), events);
    }

    @Test public void blackBarOrCancelledTouchCannotRestartFromMoveLongPressOrSecondFinger() {
        assertFalse(gesture.down(5, 5, true, viewport));
        gesture.move(50, 50);
        gesture.secondFinger(55, 55);
        gesture.scrollTo(55, 30);
        gesture.up(50, 50, 40);
        gesture.down(20, 30, true, viewport);
        gesture.cancel();
        assertFalse(gesture.longPress());
        gesture.up(20, 30, 400);
        assertTrue(events.isEmpty());
    }

    @Test public void secondFingerEndsDragAndScrollDoesNotLeaveAPendingTap() {
        gesture.down(10, 30, true, viewport);
        gesture.move(16, 30);
        gesture.secondFinger(18, 40);
        gesture.scrollTo(18, 16);
        gesture.fingerLifted();
        gesture.move(21, 35);
        gesture.up(21, 35, 100);
        assertEquals(Arrays.asList("at 10,5", "buttons 1", "at 16,5", "buttons 0", "at 16,5",
                "scroll true -24.0"), events);
    }

    @Test public void relativeTouchpadRetainsMotionLongPressDragAndTwoFingerRightClick() {
        gesture.down(4, 1, false, viewport);
        assertTrue(gesture.longPress());
        gesture.move(7, 9);
        gesture.up(7, 9, 800);
        gesture.down(4, 1, false, viewport);
        gesture.secondFinger(4, 2);
        gesture.fingerLifted();
        gesture.up(4, 2, 100);
        assertEquals(Arrays.asList("buttons 1", "move 3.0,8.0", "buttons 0", "click 4"), events);
    }

    @Test public void forwardsEachDeltaIncludingSlopAndFinalPositionWithoutAnExtraClick() {
        gesture.down(50, 30, false, viewport);
        gesture.secondFinger(50, 40);
        gesture.scrollTo(50, 36, 1);
        gesture.scrollTo(50, 10, 2);
        gesture.scrollTo(50, 2, 3);
        gesture.scrollTo(50, 13, 4);
        gesture.fingerLifted();
        gesture.scrollTo(50, 4, 5);
        gesture.up(50, 13, 100);
        assertEquals(List.of("scroll false -30.0", "scroll false -8.0", "scroll false 11.0"), events);
    }

    @Test public void touchSlopPreservesTwoFingerRightClick() {
        gesture.down(50, 30, false, viewport);
        gesture.secondFinger(50, 40);
        gesture.scrollTo(50, 36);
        gesture.fingerLifted();
        gesture.up(50, 36, 100);
        assertEquals(Arrays.asList("click 4"), events);
    }
}
