package io.github.externalvnc.controller;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Bitmap;
import io.github.externalvnc.R;
import io.github.externalvnc.common.BusinessException;
import java.util.function.Consumer;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Rect;
import android.graphics.RectF;
import android.view.View;
import io.github.externalvnc.common.DesktopViewport;

final class RemoteFrameView extends View {
    interface DrawListener { void drawn(RemoteFrameView view, long sequence); }

    private static final int[] PATTERN_COLORS = {0xffff3030, 0xff30ff30, 0xff3030ff, 0xffffffff};
    private final android.text.TextPaint paint = new android.text.TextPaint(
            Paint.FILTER_BITMAP_FLAG | Paint.ANTI_ALIAS_FLAG);
    private final Rect bitmapSource = new Rect();
    private final RectF bitmapDestination = new RectF();
    private final DesktopImage image;
    private final Consumer<BusinessException> errors;
    private final RemoteFrameView.DrawListener drawn;
    private Bitmap failedImage;
    private boolean diagnosticPattern, nativeMode;
    private long lastDrawnEpoch, lastDrawnGeneration, lastDrawnFrame;
    private long lastDrawDurationNs;

    RemoteFrameView(Context context, DesktopImage image, Consumer<BusinessException> errors, RemoteFrameView.DrawListener drawn) {
        super(context);
        this.image = image;
        this.errors = errors;
        this.drawn = drawn;
        setBackgroundColor(Color.BLACK);
    }

    boolean drawFailed() { return failedImage != null && failedImage == image.bitmap; }
    long lastDrawnFrame() { return lastDrawnFrame; }
    long lastDrawDurationNs() { return lastDrawDurationNs; }

    /** The same bitmap can establish a newly bound output after it is drawn again. */
    void requireOutputProof() { lastDrawnFrame = 0; }

    void retryDrawing() {
        failedImage = null;
        invalidate();
    }

    boolean showsPattern() { return diagnosticPattern; }

    void nativeMode(boolean value) {
        if (nativeMode == value) return;
        nativeMode = value;
        setBackgroundColor(value ? Color.TRANSPARENT : Color.BLACK);
        invalidate();
    }

    void recordPosted(long durationNs) {
        if (lastDrawnFrame == image.frameSequence && lastDrawnEpoch == image.frameEpoch
                && lastDrawnGeneration == image.frameGeneration) return;
        lastDrawnEpoch = image.frameEpoch;
        lastDrawnGeneration = image.frameGeneration;
        lastDrawnFrame = image.frameSequence;
        lastDrawDurationNs = durationNs;
        drawn.drawn(this, lastDrawnFrame);
    }

    void setPattern(boolean enabled) {
        diagnosticPattern = enabled;
        invalidate();
    }

    @Override protected void onDraw(Canvas canvas) {
        super.onDraw(canvas);
        if (diagnosticPattern) {
            drawPattern(canvas);
        } else if (nativeMode) {
            drawNativeOverlay(canvas);
        } else if (!drawJavaBitmap(canvas)) {
            drawEmpty(canvas);
        }
    }

    private void drawPattern(Canvas canvas) {
        for (int i = 0; i < PATTERN_COLORS.length; i++) {
            paint.setColor(PATTERN_COLORS[i]);
            canvas.drawRect(i * getWidth() / 4f, 0, (i + 1) * getWidth() / 4f, getHeight(), paint);
        }
    }

    private void drawNativeOverlay(Canvas canvas) {
        if (hasStallMessage()) drawStallMessage(canvas);
        else if (!image.hasFrame()) drawMessage(canvas, image.message);
    }

    private boolean drawJavaBitmap(Canvas canvas) {
        if (image.bitmap == null || drawFailed()) return false;
        long started = System.nanoTime();
        DesktopViewport v = image.viewport(getWidth(), getHeight());
        paint.setColor(Color.WHITE);
        try {
            bitmapSource.set(v.x, v.y, v.x + v.width, v.y + v.height);
            bitmapDestination.set(v.left, v.top, v.right, v.bottom);
            canvas.drawBitmap(image.bitmap, bitmapSource, bitmapDestination, paint);
            failedImage = null;
        } catch (RuntimeException error) {
            failedImage = image.bitmap;
            post(() -> reportDrawFailure(error));
            return false;
        }
        recordPosted(System.nanoTime() - started);
        if (hasStallMessage()) drawStallMessage(canvas);
        return true;
    }

    private boolean hasStallMessage() { return image.overlay != null || image.frameStalled; }

    private void drawEmpty(Canvas canvas) {
        if (hasStallMessage() && !drawFailed()) {
            drawStallMessage(canvas);
        } else {
            drawMessage(canvas, drawFailed() ? getResources().getString(R.string.error_render) : image.message);
        }
    }

    private void drawMessage(Canvas canvas, String message) {
        if (message == null) return;
        paint.setColor(0xff80ebd0);
        paint.setTextSize(Math.max(24, getWidth() / 42f));
        canvas.drawText(message, getWidth() * .05f, getHeight() / 2f, paint);
    }

    private void reportDrawFailure(RuntimeException error) {
        if (isShown() && drawFailed()) {
            errors.accept(new BusinessException(BusinessException.Code.RENDER_FAILED, error));
        }
    }

    private void drawStallMessage(Canvas canvas) {
        String message = image.overlay == null ? getResources().getString(R.string.session_frame_stalled) : image.overlay;
        int margin = Ui.dp(getContext(), 12);
        int padding = Ui.dp(getContext(), 10);
        paint.setTextSize(Ui.dp(getContext(), 14));
        if (getWidth() > 0) {
            message = android.text.TextUtils.ellipsize(message, paint,
                    Math.max(0, getWidth() - 2f * (padding + margin)),
                    android.text.TextUtils.TruncateAt.END).toString();
        }
        paint.setColor(0xdd101820);
        canvas.drawRoundRect(margin, margin, margin + 2f * padding + paint.measureText(message),
                margin + Ui.dp(getContext(), 36), padding, padding, paint);
        paint.setColor(Color.WHITE);
        canvas.drawText(message, margin + padding, margin + Ui.dp(getContext(), 23), paint);
    }
}
