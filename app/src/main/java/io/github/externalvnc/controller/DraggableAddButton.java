package io.github.externalvnc.controller;

import android.annotation.SuppressLint;
import android.content.Context;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewConfiguration;

import com.google.android.material.floatingactionbutton.FloatingActionButton;

final class DraggableAddButton extends FloatingActionButton {
    private final int touchSlop;
    private final int margin;
    private float horizontal = 1f, vertical = 1f;
    private float downX, downY, startX, startY;
    private boolean dragging;

    DraggableAddButton(Context context) {
        super(context);
        touchSlop = ViewConfiguration.get(context).getScaledTouchSlop();
        margin = Ui.dp(context, 20);
    }

    float horizontal() { return horizontal; }
    float vertical() { return vertical; }

    void setPosition(float horizontal, float vertical) {
        this.horizontal = constrain(horizontal);
        this.vertical = constrain(vertical);
        position();
    }

    void position() {
        if (!(getParent() instanceof View parent) || getWidth() == 0) return;
        setX(margin + horizontal * travel(parent.getWidth(), getWidth()));
        setY(margin + vertical * travel(parent.getHeight(), getHeight()));
    }

    @Override public boolean performClick() { return !dragging && super.performClick(); }

    // Material's touch handler invokes performClick for taps. Starting a drag cancels that gesture.
    @SuppressLint("ClickableViewAccessibility")
    @Override public boolean onTouchEvent(MotionEvent event) {
        switch (event.getActionMasked()) {
            case MotionEvent.ACTION_DOWN:
                dragging = false;
                downX = event.getRawX();
                downY = event.getRawY();
                startX = getX();
                startY = getY();
                return super.onTouchEvent(event);
            case MotionEvent.ACTION_MOVE:
                float dx = event.getRawX() - downX;
                float dy = event.getRawY() - downY;
                if (!dragging && Math.hypot(dx, dy) > touchSlop) {
                    dragging = true;
                    getParent().requestDisallowInterceptTouchEvent(true);
                    MotionEvent cancel = MotionEvent.obtain(event);
                    cancel.setAction(MotionEvent.ACTION_CANCEL);
                    super.onTouchEvent(cancel);
                    cancel.recycle();
                }
                if (dragging && getParent() instanceof View parent) {
                    setPosition((startX + dx - margin) / travel(parent.getWidth(), getWidth()),
                            (startY + dy - margin) / travel(parent.getHeight(), getHeight()));
                    return true;
                }
                break;
            case MotionEvent.ACTION_UP:
            case MotionEvent.ACTION_CANCEL:
                if (dragging) {
                    dragging = false;
                    getParent().requestDisallowInterceptTouchEvent(false);
                    return true;
                }
                break;
            default:
                break;
        }
        return super.onTouchEvent(event);
    }

    private float travel(int body, int button) { return Math.max(1, body - button - 2 * margin); }
    private static float constrain(float value) { return Math.max(0, Math.min(1, value)); }
}
