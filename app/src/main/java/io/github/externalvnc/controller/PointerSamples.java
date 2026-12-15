package io.github.externalvnc.controller;

import android.view.InputDevice;
import android.view.MotionEvent;
import io.github.externalvnc.common.InputSource;

/** Reads each Android sample once and keeps absolute and relative axes in their native units. */
final class PointerSamples {
    private boolean known;
    private float lastX, lastY;

    void reset() { known = false; }

    void screen(MotionEvent event, TouchGesture.Input input) {
        for (int index = 0; index <= event.getHistorySize(); index++) {
            screenSample(axis(event, MotionEvent.AXIS_X, index), axis(event, MotionEvent.AXIS_Y, index),
                    time(event, index), input);
        }
    }

    void captured(MotionEvent event, TouchGesture.Input input) {
        boolean explicit = hasRelativeAxes(event);
        if (!explicit && !event.isFromSource(InputDevice.SOURCE_MOUSE_RELATIVE)) {
            screen(event, input);
            return;
        }
        int xAxis = explicit ? MotionEvent.AXIS_RELATIVE_X : MotionEvent.AXIS_X;
        int yAxis = explicit ? MotionEvent.AXIS_RELATIVE_Y : MotionEvent.AXIS_Y;
        for (int index = 0; index <= event.getHistorySize(); index++) {
            input.relative(InputSource.CAPTURED_MOUSE, axis(event, xAxis, index), axis(event, yAxis, index),
                    time(event, index));
        }
    }

    boolean dispatchCaptured(MotionEvent event, int buttons, TouchGesture.Input input, Runnable cancel) {
        input.captured(InputSource.CAPTURED_MOUSE, event.getHistorySize(), event.getEventTime());
        int action = event.getActionMasked();
        if (action == MotionEvent.ACTION_CANCEL) {
            cancel.run();
            return true;
        }
        int next = TouchpadView.mouseButtons(action, event.getButtonState(), event.getActionButton(), buttons);
        if (next != buttons) input.buttons(next);
        return switch (action) {
            case MotionEvent.ACTION_MOVE, MotionEvent.ACTION_HOVER_MOVE -> {
                captured(event, input);
                yield true;
            }
            case MotionEvent.ACTION_DOWN, MotionEvent.ACTION_UP,
                 MotionEvent.ACTION_BUTTON_PRESS, MotionEvent.ACTION_BUTTON_RELEASE -> true;
            case MotionEvent.ACTION_SCROLL -> {
                wheel(event, input);
                yield true;
            }
            default -> false;
        };
    }

    void anchor(MotionEvent event) {
        lastX = event.getX();
        lastY = event.getY();
        known = true;
    }

    private void screenSample(float x, float y, long time, TouchGesture.Input input) {
        if (known) input.relative(InputSource.SCREEN_MOUSE, x - lastX, y - lastY, time);
        lastX = x;
        lastY = y;
        known = true;
    }

    private static boolean hasRelativeAxes(MotionEvent event) {
        InputDevice device = event.getDevice();
        if (device != null && (device.getMotionRange(MotionEvent.AXIS_RELATIVE_X, event.getSource()) != null
                || device.getMotionRange(MotionEvent.AXIS_RELATIVE_Y, event.getSource()) != null)) return true;
        for (int index = 0; index <= event.getHistorySize(); index++) {
            if (axis(event, MotionEvent.AXIS_RELATIVE_X, index) != 0f
                    || axis(event, MotionEvent.AXIS_RELATIVE_Y, index) != 0f) return true;
        }
        return false;
    }

    static void wheel(MotionEvent event, TouchGesture.Input input) {
        for (int index = 0; index <= event.getHistorySize(); index++) {
            float ticks = axis(event, MotionEvent.AXIS_VSCROLL, index);
            if (ticks != 0f) input.wheel(ticks, time(event, index));
        }
    }

    private static long time(MotionEvent event, int index) {
        return index == event.getHistorySize() ? event.getEventTime() : event.getHistoricalEventTime(index);
    }

    private static float axis(MotionEvent event, int axis, int index) {
        return index == event.getHistorySize() ? event.getAxisValue(axis) : event.getHistoricalAxisValue(axis, index);
    }
}
