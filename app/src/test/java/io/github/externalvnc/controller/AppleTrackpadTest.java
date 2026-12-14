package io.github.externalvnc.controller;

import io.github.externalvnc.common.InputSource;
import io.github.externalvnc.common.TrackpadPinchAction;
import io.github.externalvnc.common.TrackpadSettings;
import io.github.externalvnc.common.TrackpadSwipe;
import io.github.externalvnc.common.TrackpadThreeFingerAction;
import java.util.ArrayList;
import java.util.List;
import org.junit.Test;
import static org.junit.Assert.*;

public class AppleTrackpadTest implements TouchGesture.Input {
    private final List<String> actions = new ArrayList<>();
    private final AppleTrackpad pad = new AppleTrackpad(this, 5, 1, 300);

    @Override public void absolute(int x, int y) { fail("unexpected absolute input"); }
    @Override public void wheel(float ticks, long timeMs) { fail("physical wheel"); }
    @Override public void click(int mask) { actions.add("tap" + mask); }
    @Override public void buttons(int mask) { actions.add("mask" + mask); }
    @Override public void swipe(TrackpadSwipe direction) { actions.add(direction.name()); }
    @Override public void pinchZoom(boolean zoomIn, TrackpadPinchAction action) {
        actions.add((zoomIn ? "zoom_in:" : "zoom_out:") + action.name());
    }
    @Override public void relative(InputSource source, float x, float y, long timeMs) {
        assertEquals(InputSource.TOUCHPAD, source);
        actions.add("move");
    }
    @Override public void touchScroll(float dy, boolean direct, long timeMs) {
        assertFalse(direct);
        actions.add(dy > 0 ? "up" : "down");
    }
    @Override public void horizontalScroll(float dx, long timeMs) { actions.add(dx > 0 ? "left" : "right"); }

    private int discarded;
    @Override public void resetTouchScroll(boolean discardQueued) {
        if (discardQueued) discarded++;
    }

    private void pair() {
        pad.down(10, 10, 100);
        pad.add(2, 30, 10, 40, 110);
    }

    @Test public void tapThenPressDragsAndCancelReleasesExactlyOnce() {
        pad.down(30, 50, 1);
        pad.move(31, 50, 0, 5);
        pad.lift(true, 35);
        pad.down(30, 50, 120);
        pad.move(100, 50, 0, 130);
        pad.cancel();
        pad.cancel();
        assertEquals(List.of("tap1", "mask1", "move", "mask0"), actions);
    }

    @Test public void pinchAndFourFingersNeverInjectCommands() {
        pair();
        pad.move(32, 18, 70, 120);
        pad.move(32, 120, 71, 140);
        pad.lift(false, 170);
        pad.lift(true, 180);
        pair();
        pad.add(3, 30, 10, 0, 113);
        pad.add(4, 30, 10, 0, 116);
        pad.move(230, 10, 0, 130);
        pad.lift(false, 150);
        pad.lift(true, 160);
        assertTrue(actions.isEmpty());
    }

    @Test public void pairTapRightClicksAndSinglePointerRemainderDoesNotMove() {
        pair();
        pad.lift(false, 120);
        pad.move(500, 10, 0, 130);
        pad.lift(true, 140);
        assertEquals(List.of("tap4"), actions);
    }

    @Test public void naturalScrollCoastsAndNextContactStopsIt() {
        pair();
        pad.move(30, 25, 40, 120);
        pad.move(30, 15, 40, 130);
        pad.lift(false, 135);
        pad.lift(true, 138);
        assertTrue(pad.tick(145));
        assertEquals(List.of("up", "down", "down"), actions);
        pad.down(0, 0, 148);
        assertFalse(pad.tick(161));
        pad.cancel();
    }

    @Test public void delayedLastLiftAndPausedAnimationDoNotReplayMomentum() {
        pair();
        pad.move(30, 25, 40, 120);
        pad.lift(false, 125);
        pad.lift(true, 190);
        assertFalse(pad.coasting());
        int before = discarded;
        pair();
        assertTrue(discarded > before);
        pad.move(30, 25, 40, 120);
        pad.lift(false, 125);
        pad.lift(true, 127);
        before = discarded;
        assertFalse(pad.tick(200));
        assertTrue(discarded > before);
        assertEquals(List.of("up", "up"), actions);
    }

    @Test public void horizontalAxisLocksAndInertiaIsBounded() {
        pair();
        pad.move(10, 12, 40, 120);
        pad.move(8, 50, 40, 135);
        pad.lift(false, 138);
        pad.lift(true, 139);
        assertTrue(pad.tick(150));
        for (int t = 166; t <= 950; t += 16) pad.tick(t);
        assertFalse(pad.coasting());
        assertTrue(actions.stream().allMatch("right"::equals));
    }

    @Test public void threeFingersEmitJustOneShortcutInEachDirection() {
        for (int[] delta : new int[][]{{-80, 0}, {80, 0}, {0, -80}, {0, 80}}) {
            pair();
            pad.add(3, 0, 0, 0, 115);
            pad.move(delta[0], delta[1], 0, 120);
            pad.move(delta[0] * 2, delta[1] * 2, 0, 130);
            pad.lift(false, 140);
            pad.lift(true, 150);
        }
        assertEquals(List.of("NEXT_SPACE", "PREVIOUS_SPACE", "MISSION_CONTROL", "APP_WINDOWS"), actions);
    }

    @Test public void configuredPinchEmitsBoundedZoomStepsWithoutScrolling() {
        pad.setConfig(new TrackpadSettings(TrackpadPinchAction.COMMAND_ZOOM, TrackpadThreeFingerAction.SPACES));
        pair(); // initial span = 40
        pad.move(30, 10, 72, 120);  // +32 >= 28 -> 1 zoom_in, anchor -> 68
        pad.move(30, 10, 102, 130); // +34 >= 28 -> 1 zoom_in, anchor -> 96
        pad.move(30, 10, 62, 140);  // -34 <= -28 -> 1 zoom_out, anchor -> 68
        pad.lift(false, 150);
        pad.lift(true, 160);
        assertEquals(List.of("zoom_in:COMMAND_ZOOM", "zoom_in:COMMAND_ZOOM", "zoom_out:COMMAND_ZOOM"), actions);
    }

    @Test public void configuredThreeFingerNavigationAndDisabledModesWork() {
        pad.setConfig(new TrackpadSettings(TrackpadPinchAction.NONE, TrackpadThreeFingerAction.NAVIGATION));
        for (int[] delta : new int[][]{{-80, 0}, {80, 0}, {0, -80}, {0, 80}}) {
            pair();
            pad.add(3, 0, 0, 0, 115);
            pad.move(delta[0], delta[1], 0, 120);
            pad.lift(false, 130);
            pad.lift(true, 140);
        }
        assertEquals(List.of("NAV_FORWARD", "NAV_BACK", "MISSION_CONTROL", "APP_WINDOWS"), actions);
        actions.clear();
        pad.setConfig(new TrackpadSettings(TrackpadPinchAction.CTRL_SCROLL, TrackpadThreeFingerAction.DISABLED));
        pair();
        pad.add(3, 0, 0, 0, 215);
        pad.move(-100, 0, 0, 220);
        pad.lift(false, 230);
        pad.lift(true, 240);
        assertTrue(actions.isEmpty());
    }
}
