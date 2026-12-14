package io.github.externalvnc.controller;

import io.github.externalvnc.common.BusinessException;
import io.github.externalvnc.common.BusinessException.Code;
import io.github.externalvnc.common.PresentationContinuation;
import io.github.externalvnc.common.PresentationTimer;
import io.github.externalvnc.common.PresentationFlightRunner;
import io.github.externalvnc.common.PresentOutcome;
import io.github.externalvnc.service.SessionService;
import io.github.externalvnc.service.SessionService.Frame;
import io.github.externalvnc.service.NativeGpuPost;
import io.github.externalvnc.service.NativePostResult;
import java.util.concurrent.Executor;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.Supplier;

/** UI establishes a stable output; ordinary frames post and retire on the worker. */
final class ViewerFramePresenter {
    private final SessionService sessions;
    private final DesktopImage image;
    private final Supplier<DesktopOutput> output;
    private final Runnable cancelInput, updateFocus;
    private final Consumer<BusinessException> failure;
    private volatile NativeBinding binding;

    private record NativeBinding(DesktopOutput output, NativeSurfaceTarget surface,
                                 long revision, long epoch, long generation, int width, int height) {
        boolean matches(Frame frame, long currentRevision) {
            return revision == currentRevision && epoch == frame.epoch && generation == frame.generation
                    && width == frame.width && height == frame.height;
        }
    }

    ViewerFramePresenter(SessionService sessions, DesktopImage image, Supplier<DesktopOutput> output,
                         Runnable cancelInput, Runnable updateFocus, Consumer<BusinessException> failure) {
        this.sessions = sessions;
        this.image = image;
        this.output = output;
        this.cancelInput = cancelInput;
        this.updateFocus = updateFocus;
        this.failure = failure;
    }

    /** Called on UI before the session suspends its presentation scheduler. */
    void suspendGpu() {
        DesktopOutput target = output.get();
        if (target != null && target.retireGpuForPause()) binding = null;
    }

    /** Called on UI when frame recovery requests rebinding the active native output. */
    boolean rebuildNativeOutput() {
        DesktopOutput target = output.get();
        if (target == null || !target.rebuildNativeOutput()) return false;
        binding = null;
        return true;
    }

    /** UI callback for the output identity established by this presenter. */
    void nativeSurfaceChanged(SessionService.Observer observer, boolean destroyed) {
        if (sessions != null && !destroyed) sessions.nativeOutputChanged(observer);
    }

    void present(Frame frame) {
        if (!sessions.acceptsFrame(frame)) return;
        binding = null;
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

    boolean prepareNative(Frame frame, long revision, Executor worker, BooleanSupplier current,
                          Consumer<NativePostResult> done) {
        if (frame.nativeDelivery == null) return false;
        if (!current.getAsBoolean() || !sessions.acceptsFrame(frame)) {
            done.accept(new NativePostResult(PresentOutcome.STALE, null));
            return true;
        }
        binding = null;
        try {
            boolean resized = !image.matches(frame);
            if (resized) cancelInput.run();
            DesktopOutput target = output.get();
            NativeSurfaceTarget surface = target.prepareNative(frame, revision);
            if (surface == null || !current.getAsBoolean()) {
                done.accept(new NativePostResult(PresentOutcome.STALE, null));
                return true;
            }
            NativeBinding prepared = new NativeBinding(target, surface, revision, frame.epoch,
                    frame.generation, frame.width, frame.height);
            worker.execute(() -> postPrepared(frame, prepared, resized, current, worker, done));
        } catch (RuntimeException | OutOfMemoryError error) {
            done.accept(failedPost(error));
        }
        return true;
    }

    boolean nativeWorkerReady(long revision) {
        NativeBinding selected = binding;
        return selected != null && selected.revision() == revision;
    }

    boolean nativeContinuationReady(long revision) {
        NativeBinding selected = binding;
        return selected != null && selected.revision() == revision && selected.surface().usesGpu();
    }

    PresentationContinuation continueWorker(Frame frame, long revision, BooleanSupplier current) {
        NativeBinding selected = binding;
        if (selected == null || !selected.matches(frame, revision) || !selected.surface().usesGpu()) return null;
        return selected.surface().continueWorker(frame.nativeDelivery,
                () -> binding == selected && current.getAsBoolean());
    }

    long presentWorker(Frame frame, long revision, BooleanSupplier current) {
        NativeBinding selected = binding;
        if (selected == null || !selected.matches(frame, revision)) return -1;
        // Target retirement drains a running producer. No View access on this path.
        long bytes = selected.surface().post(frame.nativeDelivery,
                () -> binding == selected && current.getAsBoolean());
        // -2 is a confirmed system post rejection, not stale admission (-1).
        // The scheduler retries only after retiring this lease.
        return bytes;
    }

    void workerStatus(Frame frame, long revision) {
        NativeBinding selected = binding;
        if (selected == null || !selected.matches(frame, revision) || output.get() != selected.output()
                || !selected.output().owns(selected.surface()) || frame.sequence <= image.frameSequence) return;
        boolean redraw = image.frameStalled;
        image.appliedNative(frame);
        image.frameStalled = false;
        if (redraw) {
            selected.output().frame.invalidate();
            selected.output().cursor.invalidate();
        }
    }

    private void postPrepared(Frame frame, NativeBinding prepared, boolean resized, BooleanSupplier current,
                              Executor worker, Consumer<NativePostResult> done) {
        if (prepared.surface().usesGpu()) {
            postGpuPrepared(frame, prepared, resized, current, worker, done);
            return;
        }
        long started = System.nanoTime();
        long bytes;
        try {
            bytes = prepared.surface().post(frame.nativeDelivery, current);
        } catch (RuntimeException | OutOfMemoryError error) {
            done.accept(failedPost(error));
            return;
        }
        long elapsed = System.nanoTime() - started;
        var outcome = PresentOutcome.nativeWindow(bytes);
        // Return ownership to the service before posting the UI status.
        done.accept(new NativePostResult(outcome,
                () -> acknowledge(frame, prepared, resized, current, outcome, elapsed)));
    }

    private void postGpuPrepared(Frame frame, NativeBinding prepared, boolean resized, BooleanSupplier current,
                                 Executor worker, Consumer<NativePostResult> done) {
        PreparedVulkanDelivery flight;
        try {
            flight = new PreparedVulkanDelivery(frame.nativeDelivery, prepared.surface(), worker, current);
        } catch (RuntimeException | LinkageError | OutOfMemoryError error) {
            prepared.surface().failGpu();
            done.accept(gpuPreparedResult(frame, prepared, resized, current, PresentOutcome.FAILED, 0));
            return;
        }
        new PresentationFlightRunner(flight, current, worker, PresentationTimer::schedule, System::nanoTime,
                (result, ignored) -> done.accept(gpuPreparedResult(frame, prepared, resized, current,
                        flight.result(result), result.durationNs()))).run();
    }

    private NativePostResult gpuPreparedResult(Frame frame, NativeBinding prepared, boolean resized,
            BooleanSupplier current, PresentOutcome outcome, long durationNs) {
        var proof = new NativeGpuPost(durationNs, () -> {
            if (current.getAsBoolean()) prepared.surface().failGpu();
            else prepared.surface().retire();
        });
        // GPU failure uses a fresh Surface for CPU fallback, not the generic rendering error.
        Runnable status = outcome.accepted()
                ? () -> acknowledge(frame, prepared, resized, current, outcome, durationNs) : null;
        return new NativePostResult(outcome, status, proof);
    }

    private NativePostResult failedPost(Throwable error) {
        return new NativePostResult(PresentOutcome.FAILED,
                () -> failure.accept(new BusinessException(Code.RENDER_FAILED, error)));
    }

    private void acknowledge(Frame frame, NativeBinding prepared, boolean resized,
                             BooleanSupplier current, PresentOutcome outcome, long elapsed) {
        DesktopOutput target = prepared.output();
        if (!current.getAsBoolean() || output.get() != target || !target.owns(prepared.surface())
                || !sessions.acceptsFrame(frame)) return;
        if (outcome.state() == PresentOutcome.State.RETRY) {
            failure.accept(new BusinessException(Code.RENDER_FAILED,
                    new IllegalStateException("NativeWindow post rejected")));
            return;
        }
        if (!outcome.accepted()) return;
        acknowledgePixels(frame, target, resized, outcome, elapsed);
        if (current.getAsBoolean() && output.get() == target && target.owns(prepared.surface())) binding = prepared;
    }

    private void acknowledgePixels(Frame frame, DesktopOutput target, boolean resized, PresentOutcome outcome,
                                   long elapsed) {
        boolean redrawOverlay = resized || image.frameStalled;
        image.appliedNative(frame);
        image.frameStalled = false;
        sessions.frameApplied(frame, elapsed);
        if (outcome.changed()) target.frame.recordPosted(elapsed);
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
