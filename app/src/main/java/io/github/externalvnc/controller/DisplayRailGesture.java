package io.github.externalvnc.controller;

/** Separates a tool selection from one vertical display navigation gesture. */
final class DisplayRailGesture {
    private final float slop, minimum;
    private float startX, startY;
    private boolean cancelled, moved;

    DisplayRailGesture(float slop, float minimum) {
        this.slop = slop;
        this.minimum = minimum;
    }

    void begin(float x, float y) {
        startX = x;
        startY = y;
        cancelled = moved = false;
    }

    boolean consume(float x, float y, boolean multipleOrCancelled) {
        cancelled |= multipleOrCancelled;
        moved |= Math.hypot(x - startX, y - startY) > slop;
        return moved || cancelled;
    }

    int direction(float x, float y) {
        float dy = y - startY;
        if (cancelled || Math.abs(dy) < minimum || Math.abs(dy) < 1.5f * Math.abs(x - startX)) return 0;
        return dy < 0 ? 1 : -1;
    }
}
