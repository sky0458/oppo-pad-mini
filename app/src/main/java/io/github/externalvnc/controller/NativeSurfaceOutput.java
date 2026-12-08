package io.github.externalvnc.controller;

import android.content.Context;
import android.graphics.PixelFormat;
import android.view.SurfaceHolder;
import android.view.SurfaceView;
import android.widget.FrameLayout;
import io.github.externalvnc.service.SessionService.Frame;

/**
 * NativeWindow owns its BufferQueue; no application-owned full bitmap, no RenderThread
 * read/write alias. The UI thread alone configures and posts a surface. Every new
 * surface/crop identity requires a fresh baseline before incremental updates.
 */
final class NativeSurfaceOutput extends SurfaceView implements SurfaceHolder.Callback {
    private NativeSurfaceGeometry geometry;
    private int bufferWidth, bufferHeight;
    private boolean ready;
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
        changed.run();
        // The lease was captured before this output revision existed.
        return false;
    }

    private boolean ready() {
        return ready && geometry != null && bufferWidth == geometry.width()
                && bufferHeight == geometry.height() && getHolder().getSurface().isValid();
    }

    long postFrame(Frame frame) {
        if (!ready()) return -1;
        var crop = geometry;
        long result = frame.nativeDelivery.applyNativeSurface(getHolder().getSurface(),
                crop.x(), crop.y(), crop.width(), crop.height());
        // Distinguish a genuine native post failure from a surface still being created.
        return result < 0 ? -2 : result;
    }

    void hide() {
        if (getVisibility() == GONE) return;
        ready = false;
        geometry = null;
        setVisibility(GONE);
    }

    @Override public void surfaceCreated(SurfaceHolder holder) {
        ready = false;
    }

    @Override public void surfaceChanged(SurfaceHolder holder, int format, int width, int height) {
        bufferWidth = width;
        bufferHeight = height;
        ready = true;
        changed.run();
    }

    @Override public void surfaceDestroyed(SurfaceHolder holder) {
        ready = false;
        changed.run();
    }
}
