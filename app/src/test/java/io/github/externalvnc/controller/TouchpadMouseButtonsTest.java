package io.github.externalvnc.controller;

import android.view.MotionEvent;
import org.junit.Test;

import static org.junit.Assert.assertEquals;

public class TouchpadMouseButtonsTest {
    @Test public void inheritedMouseStateCannotStartDragAfterOutputCancellation() {
        int left = MotionEvent.BUTTON_PRIMARY, right = MotionEvent.BUTTON_SECONDARY;
        assertEquals(0, TouchpadView.mouseButtons(MotionEvent.ACTION_MOVE, left, 0, 0));
        assertEquals(0, TouchpadView.mouseButtons(MotionEvent.ACTION_SCROLL, left, 0, 0));
        // A new right-button edge must not resurrect the left button whose
        // release was sent when the old output went away.
        assertEquals(4, TouchpadView.mouseButtons(MotionEvent.ACTION_BUTTON_PRESS, left | right, right, 0));
        assertEquals(4, TouchpadView.mouseButtons(MotionEvent.ACTION_MOVE, left | right, 0, 4));
        assertEquals(0, TouchpadView.mouseButtons(MotionEvent.ACTION_BUTTON_RELEASE, left, right, 4));
    }

    @Test public void realMouseEdgesPreserveChordAndRelease() {
        int left = MotionEvent.BUTTON_PRIMARY, right = MotionEvent.BUTTON_SECONDARY;
        assertEquals(1, TouchpadView.mouseButtons(MotionEvent.ACTION_DOWN, left, 0, 0));
        assertEquals(5, TouchpadView.mouseButtons(MotionEvent.ACTION_BUTTON_PRESS, left | right, right, 1));
        assertEquals(1, TouchpadView.mouseButtons(MotionEvent.ACTION_BUTTON_RELEASE, left, right, 5));
        assertEquals(0, TouchpadView.mouseButtons(MotionEvent.ACTION_UP, 0, 0, 1));
        assertEquals(0, TouchpadView.mouseButtons(MotionEvent.ACTION_CANCEL, left, 0, 1));
    }
}
