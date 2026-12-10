package io.github.externalvnc.controller;

import android.content.Context;
import android.graphics.PixelFormat;
import android.view.SurfaceHolder;
import android.view.SurfaceView;
import android.widget.FrameLayout;

/**
 * NativeWindow owns its BufferQueue; no application-owned full bitmap, no RenderThread
 * read/write alias. UI configures; the presentation worker alone posts. Every new
 * surface/crop identity requires a fresh baseline before incremental updates.
 */
final class NativeSurfaceOutput extends SurfaceView implements SurfaceHolder.Callback {
    private NativeSurfaceGeometry geometry;
    private int bufferWidth, bufferHeight;
    private boolean ready;
    private NativeSurfaceTarget target;
    private final Runnable changed;

    NativeSurfaceOutput(Context context, Runnable changed) {
        super(context);
        this.changed = changed;
        setVisibility(GONE);
        setClickable(false);
        getHolder().setFormat(PixelFormat.RGBA_8888);
        getHolder().addCallback(this);
    }

    boolean configure(NativeSurfaceGeometry next) {
        if (next == null) return false;
        if (next.equals(geometry) && getVisibility() == VISIBLE) return ready();
        retireTarget();
        boolean bufferChanged = geometry == null || geometry.width() != next.width() || geometry.height() != next.height();
        geometry = next;
        FrameLayout.LayoutParams layout = new FrameLayout.LayoutParams(next.outputWidth(), next.outputHeight());
        layout.leftMargin = next.left();
        layout.topMargin = next.top();
        setLayoutParams(layout);
        if (bufferChanged) {
            ready = false;
            getHolder().setFixedSize(next.width(), next.height());
        }
        setVisibility(VISIBLE);
        publishTarget();
        changed.run();
        // The lease was captured before this output revision existed.
        return false;
    }

    private boolean ready() {
        return ready && geometry != null && bufferWidth == geometry.width()
                && bufferHeight == geometry.height() && getHolder().getSurface().isValid();
    }

    NativeSurfaceTarget target() { return target; }

    private void publishTarget() {
        if (target == null && ready()) target = new NativeSurfaceTarget(getHolder().getSurface(), geometry);
    }

    private void retireTarget() {
        var previous = target;
        target = null;
        if (previous != null) previous.retire();
    }

    void hide() {
        if (getVisibility() == GONE) return;
        retireTarget();
        ready = false;
        geometry = null;
        setVisibility(GONE);
    }

    @Override public void surfaceCreated(SurfaceHolder holder) {
        retireTarget();
        ready = false;
    }

    @Override public void surfaceChanged(SurfaceHolder holder, int format, int width, int height) {
        retireTarget();
        bufferWidth = width;
        bufferHeight = height;
        ready = true;
        publishTarget();
        changed.run();
    }

    @Override public void surfaceDestroyed(SurfaceHolder holder) {
        retireTarget();
        ready = false;
        changed.run();
    }
}
