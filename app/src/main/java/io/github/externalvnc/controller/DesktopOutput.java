package io.github.externalvnc.controller;

import android.content.Context;
import android.widget.FrameLayout;
import java.util.function.Consumer;
import io.github.externalvnc.common.BusinessException;

/** The same two lightweight drawing layers are used in both Android windows. */
final class DesktopOutput extends FrameLayout {
    final RemoteFrameView frame;
    final RemoteCursorView cursor;

    DesktopOutput(Context context, DesktopImage image, Consumer<BusinessException> errors, RemoteFrameView.DrawListener drawn) {
        super(context);
        frame = new RemoteFrameView(context, image, errors, drawn);
        cursor = new RemoteCursorView(context, image);
        addView(frame, new LayoutParams(-1, -1));
        addView(cursor, new LayoutParams(-1, -1));
    }

    void redraw() {
        frame.invalidate();
        cursor.invalidate();
    }
}
