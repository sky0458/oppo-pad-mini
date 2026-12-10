package io.github.externalvnc.controller;

import java.util.EnumSet;

/** Main-thread visibility and idle lifetime of one viewer controls overlay. */
final class OverlayVisibilityController {
    enum Phase { COLLAPSED, EXPANDING, EXPANDED, COLLAPSING }
    enum Hold { TOUCH, WINDOW, ACCESSIBILITY }

    @FunctionalInterface interface Timer {
        Runnable schedule(long delayMillis, Runnable task);
    }

    @FunctionalInterface interface Transition {
        void animate(boolean open, Runnable settled);
    }

    private final Timer timer;
    private final Transition transition;
    private final EnumSet<Hold> holds = EnumSet.noneOf(Hold.class);
    private Phase phase = Phase.COLLAPSED;
    private Runnable cancelIdle;
    private long animationToken, timerToken;

    OverlayVisibilityController(Timer timer, Transition transition) {
        this.timer = timer;
        this.transition = transition;
    }

    Phase phase() { return phase; }

    boolean openOrOpening() { return phase == Phase.EXPANDING || phase == Phase.EXPANDED; }

    void setOpen(boolean open) {
        if (openOrOpening() == open) return;
        stopTimer();
        long token = ++animationToken;
        phase = open ? Phase.EXPANDING : Phase.COLLAPSING;
        transition.animate(open, () -> {
            if (animationToken != token) return;
            phase = open ? Phase.EXPANDED : Phase.COLLAPSED;
            if (open) interacted();
            else holds.remove(Hold.ACCESSIBILITY);
        });
    }

    void hold(Hold reason, boolean held) {
        if (held ? holds.add(reason) : holds.remove(reason)) interacted();
    }

    void interacted() {
        stopTimer();
        if (phase != Phase.EXPANDED || !holds.isEmpty()) return;
        long token = timerToken;
        cancelIdle = timer.schedule(5_000, () -> {
            if (timerToken == token) setOpen(false);
        });
    }

    void reset() {
        ++animationToken;
        stopTimer();
        holds.clear();
        phase = Phase.COLLAPSED;
    }

    private void stopTimer() {
        ++timerToken;
        if (cancelIdle == null) return;
        cancelIdle.run();
        cancelIdle = null;
    }
}
