package io.github.externalvnc.controller;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.os.SystemClock;
import android.view.HapticFeedbackConstants;
import android.view.InputDevice;
import android.view.MotionEvent;
import android.view.PointerIcon;
import android.view.View;
import android.view.ViewConfiguration;
import java.util.function.Consumer;

import io.github.externalvnc.R;
import io.github.externalvnc.common.DesktopViewport;
import io.github.externalvnc.common.InputSource;
import io.github.externalvnc.common.TouchMode;
import io.github.externalvnc.common.TrackpadSettings;

/** Input overlay on the Pad. An external output leaves the whole surface available for relative input. */
final class TouchpadView extends View {
    private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final DesktopImage image;
    private final TouchGesture.Input input;
    private final TouchGesture gesture;
    private final AppleTouchAdapter apple;
    private boolean appleMode;
    private final Runnable longPress;
    private final PointerSamples mouseMotion = new PointerSamples();
    private Consumer<Boolean> captureListener;
    private boolean padOutput = true, directTouch;
    private boolean ignoringMouseDown, inputBlocked;
    private int mouseMask;

    TouchpadView(Context context, DesktopImage image, TouchGesture.Input input) {
        super(context);
        this.image = image;
        this.input = input;
        apple = new AppleTouchAdapter(this, input);
        gesture = new TouchGesture(input, ViewConfiguration.get(context).getScaledTouchSlop());
        longPress = () -> {
            if (gesture.longPress()) performHapticFeedback(HapticFeedbackConstants.LONG_PRESS);
        };
        setFocusable(true);
        setFocusableInTouchMode(true);
        setClickable(true);
    }

    void setTrackpadSettings(TrackpadSettings config) {
        apple.setConfig(config);
    }

    void setMode(boolean pad, TouchMode mode) {
        cancelInput();
        padOutput = pad;
        directTouch = mode == TouchMode.DIRECT;
        appleMode = mode == TouchMode.APPLE_TRACKPAD;
        invalidate();
    }

    void setCaptureListener(Consumer<Boolean> listener) { captureListener = listener; }

    void cancelInput() {
        removeCallbacks(longPress);
        gesture.cancel();
        apple.cancel();
        if (mouseMask != 0) input.buttons(0);
        mouseMask = 0;
        ignoringMouseDown = false;
        mouseMotion.reset();
        input.resetPointerMotion();
    }

    @Override protected void onDetachedFromWindow() {
        cancelInput();
        super.onDetachedFromWindow();
    }

    @Override public void onPointerCaptureChange(boolean hasCapture) {
        super.onPointerCaptureChange(hasCapture);
        cancelInput();
        if (captureListener != null) captureListener.accept(hasCapture);
    }

    @Override protected void onDraw(Canvas canvas) {
        if (padOutput) return;
        canvas.drawColor(0xff1f2b38);
        paint.setColor(0xffc0d8e4);
        paint.setTextSize(18 * getResources().getDisplayMetrics().scaledDensity);
        canvas.drawText(getResources().getString(appleMode ? R.string.apple_hint : R.string.touchpad_hint), 24, getHeight() / 2f, paint);
    }

    @Override public boolean performClick() {
        super.performClick();
        input.click(1);
        return true;
    }

    @Override public boolean onTouchEvent(MotionEvent event) {
        if (event.isFromSource(InputDevice.SOURCE_MOUSE)) return mouse(event);
        if (!admit(event.getActionMasked())) return true;
        input.captured(padOutput && directTouch ? InputSource.DIRECT_TOUCH : InputSource.TOUCHPAD,
                event.getHistorySize(), event.getEventTime());
        if (appleMode) {
            apple.accept(event);
            return true;
        }
        return standardTouch(event);
    }

    private boolean standardTouch(MotionEvent event) {
        float x = event.getX(), y = event.getY();
        switch (event.getActionMasked()) {
            case MotionEvent.ACTION_DOWN:
                requestFocus();
                removeCallbacks(longPress);
                if (gesture.down(x, y, padOutput && directTouch, image.viewport(getWidth(), getHeight()))) {
                    long elapsed = Math.max(0L, SystemClock.uptimeMillis() - event.getDownTime());
                    postDelayed(longPress, Math.max(0L, ViewConfiguration.getLongPressTimeout() - elapsed));
                }
                break;
            case MotionEvent.ACTION_POINTER_DOWN:
                removeCallbacks(longPress);
                if (event.getPointerCount() == 2)
                    gesture.secondFinger((x + event.getX(1)) / 2, (y + event.getY(1)) / 2);
                else gesture.cancel();
                break;
            case MotionEvent.ACTION_MOVE:
                moveGesture(event, x, y);
                break;
            case MotionEvent.ACTION_POINTER_UP:
                if (event.getPointerCount() == 2) scrollGesture(event);
                gesture.fingerLifted();
                break;
            case MotionEvent.ACTION_UP:
                removeCallbacks(longPress);
                if (gesture.finish(x, y, event.getEventTime() - event.getDownTime(), event.getEventTime())) performClick();
                break;
            case MotionEvent.ACTION_CANCEL:
                cancelInput();
                break;
            default:
                return super.onTouchEvent(event);
        }
        return true;
    }

    private void moveGesture(MotionEvent event, float x, float y) {
        int fingers = event.getPointerCount();
        if (fingers == 2) {
            scrollGesture(event);
        } else if (fingers == 1) {
            for (int index = 0; index < event.getHistorySize(); index++) {
                gesture.move(event.getHistoricalX(index), event.getHistoricalY(index),
                        event.getHistoricalEventTime(index));
            }
            gesture.move(x, y, event.getEventTime());
        }
    }

    private void scrollGesture(MotionEvent event) {
        for (int index = 0; index < event.getHistorySize(); index++) {
            gesture.scrollTo((event.getHistoricalX(0, index) + event.getHistoricalX(1, index)) / 2,
                    (event.getHistoricalY(0, index) + event.getHistoricalY(1, index)) / 2,
                    event.getHistoricalEventTime(index));
        }
        gesture.scrollTo((event.getX() + event.getX(1)) / 2, (event.getY() + event.getY(1)) / 2,
                event.getEventTime());
    }

    @Override public PointerIcon onResolvePointerIcon(MotionEvent event, int pointerIndex) {
        if (isFocused() && hasWindowFocus() && padOutput && image.cursorScale > 0 && image.bitmap != null && image.viewport(getWidth(), getHeight())
                .contains(event.getX(pointerIndex), event.getY(pointerIndex)))
            return PointerIcon.getSystemIcon(getContext(), PointerIcon.TYPE_NULL);
        return super.onResolvePointerIcon(event, pointerIndex);
    }

    @Override public boolean onGenericMotionEvent(MotionEvent event) {
        return event.isFromSource(InputDevice.SOURCE_MOUSE) ? mouse(event) : super.onGenericMotionEvent(event);
    }

    /** Uncaptured mouse coordinates are absolute on the Pad and relative on the external touchpad. */
    private boolean mouse(MotionEvent event) {
        int action = event.getActionMasked();
        if (action == MotionEvent.ACTION_CANCEL) { cancelInput(); return true; }
        if (action == MotionEvent.ACTION_HOVER_EXIT) {
            mouseMotion.reset();
            input.resetPointerMotion();
            return true;
        }
        if (!admit(action)) return true;
        input.captured(InputSource.SCREEN_MOUSE, event.getHistorySize(), event.getEventTime());
        int mask = mouseButtons(action, event.getButtonState(), event.getActionButton(), mouseMask);
        float x = event.getX(), y = event.getY();
        if (padOutput) {
            DesktopViewport v = image.viewport(getWidth(), getHeight());
            if (!v.contains(x, y) && mouseMask == 0 && mask != 0) ignoringMouseDown = true;
            if (ignoringMouseDown) {
                if (buttonMask(event.getButtonState()) == 0) ignoringMouseDown = false;
                return true;
            }
            if (mouseMask == 0 && !v.contains(x, y)) return true;
            input.absolute(v.remoteX(x), v.remoteY(y));
        } else if (action == MotionEvent.ACTION_HOVER_ENTER) {
            mouseMotion.anchor(event);
        } else mouseMotion.screen(event, input);
        if (mask != mouseMask) {
            mouseMask = mask;
            input.buttons(mask);
        }
        if (action == MotionEvent.ACTION_SCROLL) PointerSamples.wheel(event, input);
        return true;
    }

    private boolean admit(int action) {
        if (action == MotionEvent.ACTION_DOWN || action == MotionEvent.ACTION_BUTTON_PRESS) requestFocus();
        if (input.acceptsInput()) {
            inputBlocked = false;
            return true;
        }
        if (!inputBlocked) cancelInput();
        inputBlocked = true;
        return false;
    }

    /** Observation of a held button after cancellation is not a new press. */
    static int mouseButtons(int action, int state, int actionButton, int held) {
        int mask = buttonMask(state);
        int edge = buttonMask(actionButton);
        return switch (action) {
            case MotionEvent.ACTION_DOWN -> mask;
            case MotionEvent.ACTION_BUTTON_PRESS -> held & mask | edge;
            case MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> 0;
            case MotionEvent.ACTION_BUTTON_RELEASE -> held & mask & ~edge;
            default -> held & mask;
        };
    }

    static int buttonMask(int androidButtons) {
        int mask = 0;
        if ((androidButtons & MotionEvent.BUTTON_PRIMARY) != 0) mask |= 1;
        if ((androidButtons & MotionEvent.BUTTON_TERTIARY) != 0) mask |= 2;
        if ((androidButtons & MotionEvent.BUTTON_SECONDARY) != 0) mask |= 4;
        return mask;
    }
}
