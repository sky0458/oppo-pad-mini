package io.github.externalvnc.controller;

import io.github.externalvnc.common.BusinessException;
import io.github.externalvnc.common.BusinessException.Code;
import io.github.externalvnc.service.SessionService;
import io.github.externalvnc.service.SessionService.Frame;
import java.util.concurrent.Executor;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.Supplier;

/** UI prepares output identity and acknowledges; the existing worker owns native pixel posting. */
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
            if (frame.nativeDelivery == null) presentJava(frame, target, resized, started);
            else throw new IllegalStateException("Native delivery requires asynchronous presentation");
        } catch (OutOfMemoryError error) {
            image.clear();
            sessions.frameMemoryLimit(frame, error);
        } catch (RuntimeException error) {
            failure.accept(new BusinessException(Code.RENDER_FAILED, error));
        }
    }

    void presentAsync(Frame frame, Executor worker, Executor completion, BooleanSupplier current,
                      Consumer<Boolean> done) {
        if (frame.nativeDelivery == null) {
            present(frame);
            done.accept(true);
            return;
        }
        if (!current.getAsBoolean() || !sessions.acceptsFrame(frame)) {
            done.accept(false);
            return;
        }
        boolean resized = !image.matches(frame);
        if (resized) cancelInput.run();
        DesktopOutput target = output.get();
        NativeSurfaceTarget surface = target.prepareNative(frame);
        if (surface == null || !current.getAsBoolean()) {
            done.accept(false);
            return;
        }
        worker.execute(() -> postNative(frame, target, surface, resized, completion, current, done));
    }

    private void postNative(Frame frame, DesktopOutput target, NativeSurfaceTarget surface, boolean resized,
                            Executor completion, BooleanSupplier current, Consumer<Boolean> done) {
        long started = System.nanoTime();
        long bytes;
        try {
            bytes = surface.post(frame.nativeDelivery, current);
        } catch (RuntimeException | OutOfMemoryError error) {
            complete(completion, done, () -> failure.accept(new BusinessException(Code.RENDER_FAILED, error)));
            return;
        }
        long elapsed = System.nanoTime() - started;
        try {
            completion.execute(() -> acknowledge(frame, target, surface, resized, current, done, bytes, elapsed));
        } catch (java.util.concurrent.RejectedExecutionException rejected) {
            done.accept(false);
        }
    }

    private void complete(Executor completion, Consumer<Boolean> done, Runnable report) {
        try {
            completion.execute(() -> {
                try { report.run(); } finally { done.accept(false); }
            });
        } catch (java.util.concurrent.RejectedExecutionException rejected) {
            done.accept(false);
        }
    }

    private void acknowledge(Frame frame, DesktopOutput target, NativeSurfaceTarget surface, boolean resized,
                             BooleanSupplier current, Consumer<Boolean> done, long bytes, long elapsed) {
        boolean applied = false;
        try {
            if (!current.getAsBoolean() || output.get() != target || !target.owns(surface)
                    || !sessions.acceptsFrame(frame)) return;
            if (bytes == -2) {
                failure.accept(new BusinessException(Code.RENDER_FAILED,
                        new IllegalStateException("NativeWindow post rejected")));
                return;
            }
            if (bytes < 0) return;
            boolean redrawOverlay = resized || image.frameStalled;
            image.appliedNative(frame);
            image.frameStalled = false;
            sessions.frameApplied(frame, elapsed);
            if (bytes > 0) target.frame.recordPosted(elapsed);
            if (redrawOverlay) {
                target.frame.invalidate();
                target.cursor.invalidate();
            }
            if (resized) updateFocus.run();
            applied = true;
        } finally {
            done.accept(applied);
        }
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
