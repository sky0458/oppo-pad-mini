package io.github.externalvnc.controller;

import android.content.Context;
import android.view.InputDevice;
import android.view.MotionEvent;
import android.view.ViewConfiguration;
import android.widget.FrameLayout;

/** Holds just the down event of a possible outside dismissal until it becomes a remote gesture. */
final class SessionSurfaceLayout extends FrameLayout {
    private final int slop;
    private SessionControlOverlay controls;
    private FloatingKeyboardView keyboard;
    private MotionEvent outsideDown;
    private final Runnable forwardDown = this::forwardPending;

    SessionSurfaceLayout(Context context) {
        super(context);
        slop = ViewConfiguration.get(context).getScaledTouchSlop();
    }

    void installControls(SessionControlOverlay overlay, FloatingKeyboardView onscreenKeyboard) {
        controls = overlay;
        keyboard = onscreenKeyboard;
    }

    @Override protected void onLayout(boolean changed, int left, int top, int right, int bottom) {
        super.onLayout(changed, left, top, right, bottom);
        if (keyboard != null && keyboard.getVisibility() == VISIBLE) keyboard.position(this);
    }

    @Override public boolean dispatchTouchEvent(MotionEvent event) {
        int action = event.getActionMasked();
        if (action == MotionEvent.ACTION_DOWN) {
            cancelPending();
            if (!canDismiss(event)) return super.dispatchTouchEvent(event);
            outsideDown = MotionEvent.obtain(event);
            postDelayed(forwardDown, ViewConfiguration.getLongPressTimeout());
            return true;
        }
        if (outsideDown == null) return super.dispatchTouchEvent(event);
        if (action == MotionEvent.ACTION_CANCEL) {
            cancelPending();
            return true;
        }
        boolean moved = Math.hypot(event.getX() - outsideDown.getX(), event.getY() - outsideDown.getY()) > slop;
        if (action == MotionEvent.ACTION_POINTER_DOWN || moved) {
            forwardPending();
            return super.dispatchTouchEvent(event);
        }
        if (action == MotionEvent.ACTION_UP) {
            cancelPending();
            controls.close();
        }
        return true;
    }

    @Override public boolean dispatchGenericMotionEvent(MotionEvent event) {
        int action = event.getActionMasked();
        if (event.getActionButton() == MotionEvent.BUTTON_PRIMARY
                && (action == MotionEvent.ACTION_BUTTON_PRESS || action == MotionEvent.ACTION_BUTTON_RELEASE)
                && (outsideDown != null || canDismiss(event))) return true;
        return super.dispatchGenericMotionEvent(event);
    }

    private boolean canDismiss(MotionEvent event) {
        return controls != null && controls.openOrOpening()
                && !controls.hitsControls(event.getX(), event.getY())
                && !SessionControlOverlay.hit(keyboard, event.getX(), event.getY())
                && (!event.isFromSource(InputDevice.SOURCE_MOUSE)
                || (event.getButtonState() & MotionEvent.BUTTON_PRIMARY) != 0);
    }

    private void forwardPending() {
        MotionEvent start = outsideDown;
        outsideDown = null;
        removeCallbacks(forwardDown);
        if (start == null) return;
        try {
            super.dispatchTouchEvent(start);
        } finally {
            start.recycle();
        }
    }

    void cancelPending() {
        removeCallbacks(forwardDown);
        if (outsideDown == null) return;
        outsideDown.recycle();
        outsideDown = null;
    }

    @Override protected void onDetachedFromWindow() {
        cancelPending();
        super.onDetachedFromWindow();
    }
}
