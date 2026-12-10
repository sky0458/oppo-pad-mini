package io.github.externalvnc.controller;

import android.content.Context;
import android.graphics.Color;
import android.graphics.drawable.GradientDrawable;
import android.os.Bundle;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.widget.ImageButton;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import androidx.core.graphics.Insets;
import androidx.core.view.ViewCompat;
import androidx.core.view.WindowInsetsCompat;
import io.github.externalvnc.R;
import io.github.externalvnc.common.KeyboardAppearance;
import java.util.function.BiConsumer;

/** Places the keyboard within the safe area and handles dragging above its key grid. */
final class FloatingKeyboardView extends LinearLayout {
    private static final int KEY_GRID_ASPECT_RATIO = 3;
    private final OnScreenKeyboardView keys;
    private final int margin, handleHeight;
    private final float scale;
    private Insets safe = Insets.NONE;
    private float horizontal = .5f, vertical = 1f;
    private float dragOffsetX, dragOffsetY;

    FloatingKeyboardView(Context context, KeyboardAppearance appearance, BiConsumer<Integer, Boolean> keyListener, Runnable closeKeyboard) {
        super(context);
        margin = Ui.dp(context, 8);
        handleHeight = Ui.dp(context, 36);
        scale = appearance.scale();
        setOrientation(VERTICAL);
        setAlpha(appearance.opacity());
        setClickable(true);
        setFocusable(false);
        setMotionEventSplittingEnabled(false);

        GradientDrawable background = new GradientDrawable();
        background.setColor(0xff15202e);
        background.setCornerRadius(Ui.dp(context, 12));
        setBackground(background);
        setClipToOutline(true);

        FrameLayout bar = new FrameLayout(context);
        bar.addView(createHandle(context), new FrameLayout.LayoutParams(Ui.dp(context, 64), handleHeight, Gravity.CENTER));
        ImageButton close = new ImageButton(context);
        close.setId(R.id.tools_keyboard_dismiss);
        close.setImageResource(R.drawable.ic_keyboard_close);
        close.setContentDescription(context.getText(R.string.tools_keyboard_close));
        close.setBackgroundColor(Color.TRANSPARENT);
        close.setScaleType(ImageView.ScaleType.CENTER);
        close.setOnClickListener(view -> closeKeyboard.run());
        bar.addView(close, new FrameLayout.LayoutParams(Ui.dp(context, 48), handleHeight, Gravity.END | Gravity.CENTER_VERTICAL));
        addView(bar, new LayoutParams(LayoutParams.MATCH_PARENT, handleHeight));
        keys = new OnScreenKeyboardView(context);
        keys.setKeyListener(keyListener);
        keys.setSwapAltCommand(appearance.swapAltCommand());
        addView(keys, new LayoutParams(LayoutParams.MATCH_PARENT, 0, 1f));
        ViewCompat.setOnApplyWindowInsetsListener(this, (view, insets) -> {
            Insets next = insets.getInsetsIgnoringVisibility(
                    WindowInsetsCompat.Type.systemBars() | WindowInsetsCompat.Type.displayCutout());
            if (!next.equals(safe)) {
                safe = next;
                requestLayout();
            }
            return insets;
        });
    }

    private ImageButton createHandle(Context context) {
        GradientDrawable grip = new GradientDrawable();
        grip.setColor(0xffb6c6d7);
        grip.setCornerRadius(Ui.dp(context, 2));
        grip.setSize(Ui.dp(context, 28), Ui.dp(context, 4));
        ImageButton handle = new ImageButton(context);
        handle.setId(R.id.tools_keyboard_drag);
        handle.setBackgroundColor(Color.TRANSPARENT);
        handle.setImageDrawable(grip);
        handle.setScaleType(ImageView.ScaleType.CENTER);
        handle.setContentDescription(getResources().getText(R.string.tools_keyboard_drag));
        handle.setFocusable(false);
        handle.setOnTouchListener(this::drag);
        return handle;
    }

    @Override protected void onMeasure(int widthSpec, int heightSpec) {
        int availableWidth = MeasureSpec.getSize(widthSpec) - safe.left - safe.right - 2 * margin;
        int availableHeight = Math.max(0, MeasureSpec.getSize(heightSpec) - safe.top - safe.bottom - 2 * margin);
        int keyHeight = Math.max(0, availableHeight - handleHeight);
        int width = Math.round(Math.max(0, Math.min(availableWidth, keyHeight * KEY_GRID_ASPECT_RATIO)) * scale);
        int height = Math.min(availableHeight, handleHeight + width / KEY_GRID_ASPECT_RATIO);
        super.onMeasure(MeasureSpec.makeMeasureSpec(width, MeasureSpec.EXACTLY),
                MeasureSpec.makeMeasureSpec(height, MeasureSpec.EXACTLY));
    }

    void position(View parent) {
        setX(safe.left + margin + horizontal * travelX(parent));
        setY(safe.top + margin + vertical * travelY(parent));
    }

    private int travelX(View parent) {
        return Math.max(0, parent.getWidth() - safe.left - safe.right - 2 * margin - getWidth());
    }

    private int travelY(View parent) {
        return Math.max(0, parent.getHeight() - safe.top - safe.bottom - 2 * margin - getHeight());
    }

    private boolean drag(View handle, MotionEvent event) {
        switch (event.getActionMasked()) {
            case MotionEvent.ACTION_DOWN -> {
                dragOffsetX = event.getRawX() - getX();
                dragOffsetY = event.getRawY() - getY();
                handle.setPressed(true);
            }
            case MotionEvent.ACTION_MOVE -> {
                if (handle.isPressed() && getParent() instanceof View parent) {
                    horizontal = constrain((event.getRawX() - dragOffsetX - safe.left - margin)
                            / Math.max(1, travelX(parent)));
                    vertical = constrain((event.getRawY() - dragOffsetY - safe.top - margin)
                            / Math.max(1, travelY(parent)));
                    position(parent);
                }
            }
            case MotionEvent.ACTION_UP -> {
                if (handle.isPressed()) handle.performClick();
                handle.setPressed(false);
            }
            case MotionEvent.ACTION_CANCEL, MotionEvent.ACTION_POINTER_DOWN -> handle.setPressed(false);
            default -> { }
        }
        return true;
    }

    void releaseModifiers() { keys.releaseModifiers(); }

    void setSwapAltCommand(boolean swap) { keys.setSwapAltCommand(swap); }

    void savePosition(Bundle state) {
        state.putFloat("keyboardX", horizontal);
        state.putFloat("keyboardY", vertical);
    }

    void restorePosition(Bundle state) {
        horizontal = constrain(state.getFloat("keyboardX", horizontal));
        vertical = constrain(state.getFloat("keyboardY", vertical));
    }

    private static float constrain(float value) { return Math.max(0f, Math.min(1f, value)); }
}
