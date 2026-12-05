package io.github.externalvnc.controller;

import android.content.Context;
import android.content.res.ColorStateList;
import android.graphics.drawable.GradientDrawable;
import android.os.Handler;
import android.os.Looper;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewConfiguration;
import android.view.accessibility.AccessibilityEvent;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import androidx.core.graphics.ColorUtils;
import androidx.core.graphics.Insets;
import androidx.core.view.ViewCompat;
import androidx.core.view.WindowInsetsCompat;

import com.google.android.material.button.MaterialButton;
import com.google.android.material.floatingactionbutton.FloatingActionButton;

import io.github.externalvnc.R;
import java.util.EnumMap;
import java.util.function.IntConsumer;

/** Material controls in a sibling layer above the desktop and its input view. */
final class SessionControlOverlay extends FrameLayout {
    enum Category {
        OPERATE(R.id.tools_operate, R.string.tools_operate, R.drawable.ic_settings),
        KEYBOARD(R.id.session_keyboard, R.string.tools_keyboard, R.drawable.ic_keyboard),
        DISPLAY(R.id.tools_display, R.string.tools_display, R.drawable.ic_computer),
        QUALITY(R.id.tools_quality, R.string.tools_quality, R.drawable.ic_tune),
        MORE(R.id.tools_more, R.string.tools_more, R.drawable.ic_more);

        final int id, label, icon;

        Category(int id, int label, int icon) {
            this.id = id;
            this.label = label;
            this.icon = icon;
        }
    }

    private final FloatingActionButton launcher;
    private final LinearLayout container, detail;
    private final ScrollView scroll;
    private final Rail rail;
    private final TextView title;
    private final EnumMap<Category, LinearLayout> panels = new EnumMap<>(Category.class);
    private final EnumMap<Category, MaterialButton> tabs = new EnumMap<>(Category.class);
    private final OverlayVisibilityController visibility;
    private final Runnable opened, closed, renderPanel;
    private Insets safe = Insets.NONE;
    private Category category = Category.OPERATE;
    private boolean panelGesture;

    SessionControlOverlay(Context context, float opacity, boolean outputTest,
                          Runnable opened, Runnable closed, Runnable renderPanel, IntConsumer switchDisplay) {
        super(context);
        this.opened = opened;
        this.closed = closed;
        this.renderPanel = renderPanel;
        Handler main = new Handler(Looper.getMainLooper());
        visibility = new OverlayVisibilityController((delay, task) -> {
            main.postDelayed(task, delay);
            return () -> main.removeCallbacks(task);
        }, this::animatePanel);

        launcher = new FloatingActionButton(context);
        launcher.setId(R.id.session_tools);
        launcher.setSize(FloatingActionButton.SIZE_NORMAL);
        launcher.setAlpha(opacity);
        launcher.setImageResource(R.drawable.ic_settings);
        launcher.setContentDescription(getResources().getText(R.string.session_controls));
        launcher.setOnClickListener(view -> open());
        addView(launcher, new LayoutParams(-2, -2, Gravity.TOP | Gravity.RIGHT));

        container = new LinearLayout(context);
        container.setOrientation(LinearLayout.HORIZONTAL);
        container.setLayoutDirection(LAYOUT_DIRECTION_LTR);
        container.setId(R.id.connection_menu);
        container.setClickable(true);
        container.setFocusableInTouchMode(true);
        container.setVisibility(GONE);
        addView(container, new LayoutParams(-2, -1, Gravity.TOP | Gravity.RIGHT));

        detail = Ui.column(context);
        detail.setBackground(panelBackground());
        detail.setLayoutDirection(LAYOUT_DIRECTION_INHERIT);
        detail.setPadding(dp(12), dp(8), dp(12), dp(10));
        container.addView(detail, new LinearLayout.LayoutParams(dp(360), -1));

        LinearLayout header = new LinearLayout(context);
        header.setGravity(Gravity.CENTER_VERTICAL);
        title = Ui.text(context, "", com.google.android.material.R.style.TextAppearance_Material3_TitleMedium);
        header.addView(title, new LinearLayout.LayoutParams(0, -2, 1));
        var closeButton = new MaterialButton(context, null, com.google.android.material.R.attr.borderlessButtonStyle);
        closeButton.setText(R.string.session_close_controls);
        closeButton.setId(R.id.tools_close);
        closeButton.setMinHeight(dp(48));
        closeButton.setOnClickListener(view -> close());
        header.addView(closeButton);
        detail.addView(header);

        scroll = new ScrollView(context) {
            @Override protected void onScrollChanged(int x, int y, int oldX, int oldY) {
                super.onScrollChanged(x, y, oldX, oldY);
                if (y != oldY) visibility.interacted();
            }
        };
        scroll.setFillViewport(true);
        detail.addView(scroll, new LinearLayout.LayoutParams(-1, 0, 1));
        FrameLayout contents = new FrameLayout(context);
        scroll.addView(contents, new ScrollView.LayoutParams(-1, -2));

        rail = new Rail(context, switchDisplay);
        rail.setGravity(Gravity.CENTER);
        rail.setBackgroundColor(translucent(com.google.android.material.R.attr.colorSurfaceVariant, 248));
        container.addView(rail, new LinearLayout.LayoutParams(dp(60), -1));
        for (Category item : Category.values()) {
            if (outputTest && item != Category.DISPLAY) continue;
            LinearLayout panel = Ui.column(context);
            panels.put(item, panel);
            contents.addView(panel, new FrameLayout.LayoutParams(-1, -2));
            MaterialButton tab = tab(item);
            tabs.put(item, tab);
            rail.addView(tab, new LinearLayout.LayoutParams(-1, dp(52)));
        }
        category = outputTest ? Category.DISPLAY : Category.OPERATE;
        showCategory(category);
        ViewCompat.setOnApplyWindowInsetsListener(this, (view, insets) -> {
            safe = insets.getInsets(WindowInsetsCompat.Type.systemBars() | WindowInsetsCompat.Type.displayCutout());
            positionControls();
            return insets;
        });
    }

    LinearLayout panel(Category item) { return panels.get(item); }
    boolean shows(Category item) { return visibility.openOrOpening() && category == item; }
    boolean openOrOpening() { return visibility.openOrOpening(); }

    void open() { visibility.setOpen(true); }
    void close() { visibility.setOpen(false); }

    void windowFocused(boolean focused) {
        visibility.hold(OverlayVisibilityController.Hold.WINDOW, !focused);
    }

    void reset() {
        visibility.reset();
        panelGesture = false;
        container.animate().cancel();
        container.setVisibility(GONE);
        launcher.setVisibility(VISIBLE);
    }

    private MaterialButton tab(Category item) {
        var button = new MaterialButton(getContext(), null, com.google.android.material.R.attr.borderlessButtonStyle);
        button.setId(item.id);
        button.setText(item.label);
        button.setTextSize(10);
        button.setAllCaps(false);
        button.setIconResource(item.icon);
        button.setIconGravity(MaterialButton.ICON_GRAVITY_TEXT_TOP);
        button.setIconSize(dp(18));
        button.setIconPadding(dp(2));
        button.setPadding(0, 0, 0, 0);
        button.setInsetTop(dp(2));
        button.setInsetBottom(dp(2));
        button.setMinimumWidth(0);
        button.setMinWidth(0);
        button.setOnClickListener(view -> {
            showCategory(item);
            visibility.interacted();
            renderPanel.run();
        });
        return button;
    }

    private void showCategory(Category next) {
        boolean changed = category != next;
        category = next;
        title.setText(next.label);
        panels.forEach((item, panel) -> panel.setVisibility(item == next ? VISIBLE : GONE));
        tabs.forEach((item, tab) -> {
            boolean selected = item == next;
            tab.setSelected(selected);
            tab.setBackgroundTintList(ColorStateList.valueOf(selected
                    ? Ui.color(getContext(), com.google.android.material.R.attr.colorSecondaryContainer)
                    : android.graphics.Color.TRANSPARENT));
        });
        if (changed) scroll.scrollTo(0, 0);
    }

    void keyboardVisible(boolean visible) {
        MaterialButton tab = tabs.get(Category.KEYBOARD);
        if (tab != null) tab.setActivated(visible);
    }

    private void animatePanel(boolean open, Runnable settled) {
        container.animate().cancel();
        if (open) {
            launcher.setVisibility(GONE);
            if (container.getVisibility() != VISIBLE) {
                container.setAlpha(0);
                container.setTranslationX(dp(14));
                container.setVisibility(VISIBLE);
            }
            container.requestFocus();
            opened.run();
            renderPanel.run();
        } else {
            launcher.setVisibility(VISIBLE);
        }
        container.animate().alpha(open ? 1f : 0f).translationX(open ? 0f : dp(14))
                .setDuration(200).withEndAction(() -> {
                    settled.run();
                    if (!open && visibility.phase() == OverlayVisibilityController.Phase.COLLAPSED) {
                        container.setVisibility(GONE);
                        closed.run();
                    }
                }).start();
    }

    boolean hitsControls(float x, float y) {
        return hit(container, x, y) || hit(launcher, x, y);
    }

    static boolean hit(View child, float x, float y) {
        return child.getVisibility() == VISIBLE && x >= child.getX() && x < child.getX() + child.getWidth()
                && y >= child.getY() && y < child.getY() + child.getHeight();
    }

    @Override public boolean dispatchTouchEvent(MotionEvent event) {
        int action = event.getActionMasked();
        if (action == MotionEvent.ACTION_DOWN && hit(container, event.getX(), event.getY())) {
            panelGesture = true;
            visibility.hold(OverlayVisibilityController.Hold.TOUCH, true);
        }
        boolean handled = super.dispatchTouchEvent(event);
        if (panelGesture && (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL)) {
            panelGesture = false;
            visibility.hold(OverlayVisibilityController.Hold.TOUCH, false);
        }
        return handled;
    }

    @Override public boolean dispatchGenericMotionEvent(MotionEvent event) {
        if (!hit(container, event.getX(), event.getY())) return super.dispatchGenericMotionEvent(event);
        super.dispatchGenericMotionEvent(event);
        if (event.getActionMasked() == MotionEvent.ACTION_SCROLL) visibility.interacted();
        return true;
    }

    @Override public boolean requestSendAccessibilityEvent(View child, AccessibilityEvent event) {
        switch (event.getEventType()) {
            case AccessibilityEvent.TYPE_VIEW_ACCESSIBILITY_FOCUSED ->
                    visibility.hold(OverlayVisibilityController.Hold.ACCESSIBILITY, true);
            case AccessibilityEvent.TYPE_VIEW_ACCESSIBILITY_FOCUS_CLEARED ->
                    visibility.hold(OverlayVisibilityController.Hold.ACCESSIBILITY, false);
            case AccessibilityEvent.TYPE_VIEW_CLICKED, AccessibilityEvent.TYPE_VIEW_SCROLLED ->
                    visibility.interacted();
            default -> { }
        }
        return super.requestSendAccessibilityEvent(child, event);
    }

    @Override protected void onSizeChanged(int width, int height, int oldWidth, int oldHeight) {
        super.onSizeChanged(width, height, oldWidth, oldHeight);
        positionControls();
    }

    private void positionControls() {
        LayoutParams fab = (LayoutParams) launcher.getLayoutParams();
        int top = safe.top + dp(12), right = safe.right + dp(12);
        if (fab.topMargin != top || fab.rightMargin != right) {
            fab.topMargin = top;
            fab.rightMargin = right;
            launcher.setLayoutParams(fab);
        }
        LayoutParams edge = (LayoutParams) container.getLayoutParams();
        if (edge.topMargin != safe.top || edge.rightMargin != safe.right || edge.bottomMargin != safe.bottom) {
            edge.topMargin = safe.top;
            edge.rightMargin = safe.right;
            edge.bottomMargin = safe.bottom;
            container.setLayoutParams(edge);
        }
        if (getWidth() == 0) return;
        int panelWidth = Math.min(dp(360), Math.max(0, getWidth() - safe.left - safe.right - dp(60)));
        var params = (LinearLayout.LayoutParams) detail.getLayoutParams();
        if (params.width != panelWidth) {
            params.width = panelWidth;
            detail.setLayoutParams(params);
        }
    }

    private GradientDrawable panelBackground() {
        var drawable = new GradientDrawable();
        float radius = dp(16);
        drawable.setCornerRadii(new float[]{radius, radius, 0f, 0f, 0f, 0f, radius, radius});
        drawable.setColor(translucent(com.google.android.material.R.attr.colorSurface, 240));
        return drawable;
    }

    private int translucent(int themeColor, int alpha) {
        return ColorUtils.setAlphaComponent(Ui.color(getContext(), themeColor), alpha);
    }

    private int dp(int value) { return Ui.dp(getContext(), value); }

    private final class Rail extends LinearLayout {
        private final IntConsumer navigate;
        private final DisplayRailGesture gesture;
        private boolean swallowed;

        Rail(Context context, IntConsumer navigate) {
            super(context);
            this.navigate = navigate;
            setOrientation(VERTICAL);
            setClickable(true);
            gesture = new DisplayRailGesture(ViewConfiguration.get(context).getScaledTouchSlop(), dp(48));
        }

        @Override public boolean dispatchTouchEvent(MotionEvent event) {
            int action = event.getActionMasked();
            if (action == MotionEvent.ACTION_DOWN) {
                swallowed = false;
                gesture.begin(event.getX(), event.getY());
                return super.dispatchTouchEvent(event);
            }
            boolean consume = gesture.consume(event.getX(), event.getY(), event.getPointerCount() != 1
                    || action == MotionEvent.ACTION_CANCEL);
            if (!consume) return super.dispatchTouchEvent(event);
            if (!swallowed) {
                MotionEvent cancel = MotionEvent.obtain(event);
                cancel.setAction(MotionEvent.ACTION_CANCEL);
                super.dispatchTouchEvent(cancel);
                cancel.recycle();
                swallowed = true;
            }
            if (action == MotionEvent.ACTION_UP) {
                int direction = gesture.direction(event.getX(), event.getY());
                if (direction != 0) navigate.accept(direction);
            }
            return true;
        }
    }
}
