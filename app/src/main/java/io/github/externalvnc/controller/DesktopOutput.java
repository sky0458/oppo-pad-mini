package io.github.externalvnc.controller;

import android.content.Context;
import android.widget.FrameLayout;
import java.util.function.Consumer;
import io.github.externalvnc.common.BusinessException;

/** The same two lightweight drawing layers are used in both Android windows. */
final class DesktopOutput extends FrameLayout {
    final RemoteFrameView frame;
    final RemoteCursorView cursor;
    private final DesktopImage image;
    private final NativeSurfaceOutput nativeOutput;

    DesktopOutput(Context context, DesktopImage image, Consumer<BusinessException> errors, RemoteFrameView.DrawListener drawn) {
        this(context, image, errors, drawn, () -> { });
    }

    DesktopOutput(Context context, DesktopImage image, Consumer<BusinessException> errors,
                  RemoteFrameView.DrawListener drawn, Runnable nativeChanged) {
        super(context);
        this.image = image;
        nativeOutput = new NativeSurfaceOutput(context, () -> { if (isShown()) nativeChanged.run(); });
        addView(nativeOutput, new LayoutParams(-1, -1));
        frame = new RemoteFrameView(context, image, errors, drawn);
        cursor = new RemoteCursorView(context, image);
        addView(frame, new LayoutParams(-1, -1));
        addView(cursor, new LayoutParams(-1, -1));
    }

    NativeSurfaceTarget prepareNative(io.github.externalvnc.service.SessionService.Frame delivery) {
        image.prepareNative(delivery);
        frame.nativeMode(true);
        return configureNative() ? nativeOutput.target() : null;
    }

    boolean owns(NativeSurfaceTarget target) { return nativeOutput.target() == target; }

    private boolean configureNative() {
        if (!image.nativeMode || frame.showsPattern()) {
            nativeOutput.hide();
            frame.nativeMode(false);
            return false;
        }
        frame.nativeMode(true);
        return nativeOutput.configure(NativeSurfaceGeometry.of(image.viewport(getWidth(), getHeight()),
                getWidth(), getHeight()));
    }

    @Override protected void onSizeChanged(int w, int h, int oldw, int oldh) {
        super.onSizeChanged(w, h, oldw, oldh);
        if (image.nativeMode) post(this::redraw);
    }

    void redraw() {
        configureNative();
        frame.invalidate();
        cursor.invalidate();
    }
}
