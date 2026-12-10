package io.github.externalvnc.controller;

import android.app.Presentation;
import android.content.Context;
import android.os.Bundle;
import android.view.Display;
import android.view.WindowManager;
import java.util.function.Consumer;
import io.github.externalvnc.common.BusinessException;

/** Display-only window. Android input focus stays with the Activity. */
final class ExternalPresentation extends Presentation {
    private final DesktopImage image;
    private final Consumer<BusinessException> errors;
    private final RemoteFrameView.DrawListener drawn;
    private final Runnable nativeChanged;
    DesktopOutput output;

    ExternalPresentation(Context context, Display display, DesktopImage image,
                         Consumer<BusinessException> errors, RemoteFrameView.DrawListener drawn) {
        this(context, display, image, errors, drawn, () -> { });
    }

    ExternalPresentation(Context context, Display display, DesktopImage image,
                         Consumer<BusinessException> errors, RemoteFrameView.DrawListener drawn, Runnable nativeChanged) {
        super(context, display);
        this.nativeChanged = nativeChanged;
        this.image = image;
        this.errors = errors;
        this.drawn = drawn;
    }

    @Override protected void onCreate(Bundle state) {
        super.onCreate(state);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_FULLSCREEN
                | WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE);
        output = new DesktopOutput(getContext(), image, errors, drawn, nativeChanged);
        setContentView(output);
    }

}
