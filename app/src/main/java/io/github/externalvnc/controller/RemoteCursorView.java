package io.github.externalvnc.controller;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Path;
import android.view.View;
import io.github.externalvnc.common.DesktopViewport;

/** An independent transparent cursor layer; its redraw never uploads the framebuffer bitmap. */
final class RemoteCursorView extends View {
    private final Paint outline = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint fill = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Path arrow = new Path();
    private final DesktopImage image;

    RemoteCursorView(Context context, DesktopImage image) {
        super(context);
        this.image = image;
        setClickable(false);
        // macOS-style black arrow with a thin white contrasting border.
        outline.setColor(Color.WHITE);
        outline.setStyle(Paint.Style.STROKE);
        outline.setStrokeWidth(2.6f);
        outline.setStrokeJoin(Paint.Join.ROUND);
        fill.setColor(Color.BLACK);
        fill.setStyle(Paint.Style.FILL);
        arrow.moveTo(0, 0);
        arrow.lineTo(0, 30);
        arrow.lineTo(6.3f, 23.5f);
        arrow.lineTo(12.5f, 38);
        arrow.lineTo(17.1f, 35.6f);
        arrow.lineTo(11.2f, 21.8f);
        arrow.lineTo(21.7f, 21.5f);
        arrow.close();
    }

    @Override protected void onDraw(Canvas canvas) {
        super.onDraw(canvas);
        if (image.bitmap == null || image.cursorScale <= 0) return;
        DesktopViewport v = image.viewport(getWidth(), getHeight());
        if (image.cursorX < v.x || image.cursorX >= v.x + v.width
                || image.cursorY < v.y || image.cursorY >= v.y + v.height) return;
        canvas.save();
        canvas.clipRect(v.left, v.top, v.right, v.bottom);
        canvas.translate(v.localX(image.cursorX), v.localY(image.cursorY));
        // 22 px tall on a 1080p screen; stays modest on high-DPI HDMI displays.
        float defaultHeight = 22f * (float) Math.sqrt(getHeight() / 1080f);
        defaultHeight = Math.max(17f, Math.min(34f, defaultHeight));
        float size = defaultHeight / 38f * image.cursorScale;
        canvas.scale(size, size);
        canvas.drawPath(arrow, outline);
        canvas.drawPath(arrow, fill);
        canvas.restore();
    }
}
