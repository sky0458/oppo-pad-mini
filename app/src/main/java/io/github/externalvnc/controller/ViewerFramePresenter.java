package io.github.externalvnc.controller;

import io.github.externalvnc.common.BusinessException;
import io.github.externalvnc.common.BusinessException.Code;
import io.github.externalvnc.service.SessionService;
import io.github.externalvnc.service.SessionService.Frame;
import java.util.function.Consumer;
import java.util.function.Supplier;

/** The UI owns the actual output application. No per-frame callback or pixel allocation here. */
final class ViewerFramePresenter {
    private final SessionService sessions;
    private final DesktopImage image;
    private final Supplier<DesktopOutput> output;
    private final Runnable cancelInput, updateFocus;
    private final Consumer<BusinessException> failure;

    ViewerFramePresenter(SessionService sessions, DesktopImage image, Supplier<DesktopOutput> output,
                         Runnable cancelInput, Runnable updateFocus, Consumer<BusinessException> failure) {
        this.sessions = sessions;
        this.image = image;
        this.output = output;
        this.cancelInput = cancelInput;
        this.updateFocus = updateFocus;
        this.failure = failure;
    }

    void present(Frame frame) {
        if (!sessions.acceptsFrame(frame)) return;
        boolean resized = !image.matches(frame);
        if (resized) cancelInput.run();
        long started = System.nanoTime();
        DesktopOutput target = output.get();
        try {
            if (frame.nativeDelivery != null) presentNative(frame, target, resized, started);
            else presentJava(frame, target, resized, started);
        } catch (OutOfMemoryError error) {
            image.clear();
            sessions.frameMemoryLimit(frame, error);
        } catch (RuntimeException error) {
            failure.accept(new BusinessException(Code.RENDER_FAILED, error));
        }
    }

    private void presentNative(Frame frame, DesktopOutput target, boolean resized, long started) {
        long bytes = target.postNative(frame);
        if (bytes == -2) {
            failure.accept(new BusinessException(Code.RENDER_FAILED,
                    new IllegalStateException("NativeWindow post rejected")));
            return;
        }
        if (bytes < 0 || !sessions.acceptsFrame(frame)) return;
        boolean redrawOverlay = resized || image.frameStalled;
        image.appliedNative(frame);
        image.frameStalled = false;
        long elapsed = System.nanoTime() - started;
        sessions.frameApplied(frame, elapsed);
        if (bytes > 0) target.frame.recordPosted(elapsed);
        // Surface buffer post is independent of the overlay View traversal.
        // Do not invalidate the whole overlay for each successfully posted video frame.
        if (redrawOverlay) {
            target.frame.invalidate();
            target.cursor.invalidate();
        }
        if (resized) updateFocus.run();
    }

    private void presentJava(Frame frame, DesktopOutput target, boolean resized, long started) {
        boolean wasNative = image.nativeMode;
        image.apply(frame);
        if (wasNative) target.redraw();
        image.frameStalled = false;
        sessions.frameApplied(frame, System.nanoTime() - started);
        target.frame.postInvalidateOnAnimation();
        if (resized) updateFocus.run();
    }
}
