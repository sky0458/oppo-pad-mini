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
    DesktopOutput output;

    ExternalPresentation(Context context, Display display, DesktopImage image, Consumer<BusinessException> errors) {
        super(context, display);
        this.image = image;
        this.errors = errors;
    }

    @Override protected void onCreate(Bundle state) {
        super.onCreate(state);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_FULLSCREEN
                | WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE);
        output = new DesktopOutput(getContext(), image, errors);
        setContentView(output);
    }

}
