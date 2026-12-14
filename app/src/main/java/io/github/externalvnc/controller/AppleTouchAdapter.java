package io.github.externalvnc.controller;

import android.os.SystemClock;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewConfiguration;
import io.github.externalvnc.common.TrackpadSettings;

/** Centroids are invariant to MotionEvent pointer index reordering. */
final class AppleTouchAdapter implements Runnable {
    private final View view;
    private final AppleTrackpad gesture;
    private int ids;
    private boolean finishing;

    AppleTouchAdapter(View view, TouchGesture.Input input) {
        this.view = view;
        gesture = new AppleTrackpad(input, ViewConfiguration.get(view.getContext()).getScaledTouchSlop(),
                view.getResources().getDisplayMetrics().density, ViewConfiguration.getDoubleTapTimeout());
    }

    void setConfig(TrackpadSettings config) {
        view.removeCallbacks(this);
        gesture.setConfig(config);
    }

    void cancel() {
        view.removeCallbacks(this);
        ids = 0;
        finishing = false;
        gesture.cancel();
    }

    @Override public void run() {
        if (gesture.tick(SystemClock.uptimeMillis())) view.postOnAnimation(this);
    }

    void accept(MotionEvent event) {
        int action = event.getActionMasked();
        int contacts = 0;
        for (int i = 0; i < event.getPointerCount(); i++) contacts |= 1 << event.getPointerId(i);
        int changed = 1 << event.getPointerId(event.getActionIndex());
        if (action == MotionEvent.ACTION_DOWN) {
            view.removeCallbacks(this);
            view.requestFocus();
            ids = contacts;
            finishing = false;
            gesture.down(event.getX(), event.getY(), event.getEventTime());
        } else if (action == MotionEvent.ACTION_POINTER_DOWN && !finishing && (contacts ^ changed) == ids) {
            ids = contacts;
            sample(event, -1, true);
        } else if (contacts != ids || action == MotionEvent.ACTION_CANCEL || action == MotionEvent.ACTION_POINTER_DOWN) {
            cancel();
        } else {
            continueGesture(event, action, changed);
        }
    }

    private void continueGesture(MotionEvent event, int action, int changed) {
        if (!finishing) {
            for (int i = 0; i < event.getHistorySize(); i++) sample(event, i, false);
            sample(event, -1, false);
        }
        if (action == MotionEvent.ACTION_POINTER_UP || action == MotionEvent.ACTION_UP) {
            ids &= ~changed;
            if (!finishing || ids == 0) gesture.lift(ids == 0, event.getEventTime());
            finishing = true;
            if (ids == 0 && gesture.coasting()) view.postOnAnimation(this);
        }
    }

    private void sample(MotionEvent event, int history, boolean add) {
        int n = event.getPointerCount();
        float x = 0, y = 0, dx = 0, dy = 0;
        for (int i = 0; i < n; i++) {
            float px = history < 0 ? event.getX(i) : event.getHistoricalX(i, history);
            float py = history < 0 ? event.getY(i) : event.getHistoricalY(i, history);
            x += px;
            y += py;
            dx += i == 0 ? px : -px;
            dy += i == 0 ? py : -py;
        }
        float distance = n == 2 ? (float) Math.hypot(dx, dy) : 0;
        long time = history < 0 ? event.getEventTime() : event.getHistoricalEventTime(history);
        if (add) gesture.add(n, x / n, y / n, distance, time);
        else gesture.move(x / n, y / n, distance, time);
    }
}
