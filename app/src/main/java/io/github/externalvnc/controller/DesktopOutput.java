package io.github.externalvnc.controller;

import android.content.Context;
import android.widget.FrameLayout;
import android.widget.Toast;
import io.github.externalvnc.R;
import io.github.externalvnc.app.VncApplication;
import io.github.externalvnc.common.DiagnosticContext;
import io.github.externalvnc.common.LogLevel;
import java.util.function.Consumer;
import io.github.externalvnc.common.BusinessException;

/** The same two lightweight drawing layers are used in both Android windows. */
final class DesktopOutput extends FrameLayout {
    final RemoteFrameView frame;
    final RemoteCursorView cursor;
    private final DesktopImage image;
    private NativeSurfaceOutput nativeOutput;
    private final Runnable nativeChanged;
    private NativeSurfaceOutput.RecoveryKey recoveredGeometry;

    DesktopOutput(Context context, DesktopImage image, Consumer<BusinessException> errors, RemoteFrameView.DrawListener drawn) {
        this(context, image, errors, drawn, () -> { });
    }

    DesktopOutput(Context context, DesktopImage image, Consumer<BusinessException> errors,
                  RemoteFrameView.DrawListener drawn, Runnable nativeChanged) {
        super(context);
        this.image = image;
        this.nativeChanged = nativeChanged;
        if (context.getApplicationContext() instanceof VncApplication app) {
            image.vulkan.initialize(app.rendererRequest().allowsVulkan());
        } else image.vulkan.initialize(false);
        nativeOutput = createSurfaceOutput();
        addView(nativeOutput, new LayoutParams(-1, -1));
        frame = new RemoteFrameView(context, image, errors, drawn);
        cursor = new RemoteCursorView(context, image);
        addView(frame, new LayoutParams(-1, -1));
        addView(cursor, new LayoutParams(-1, -1));
    }

    private NativeSurfaceOutput createSurfaceOutput() {
        return new NativeSurfaceOutput(getContext(), image.vulkan.enabled(), this::surfaceChanged,
                this::gpuFailed, this::gpuInvalidated, this::gpuSurfaceChanged);
    }

    private void surfaceChanged(NativeSurfaceOutput source) {
        if (source == nativeOutput && isShown()) nativeChanged.run();
    }

    /** Replacing the View creates a new BufferQueue, not a new wrapper around
     * a potentially still-owned Vulkan producer. Old callbacks cannot rebind it. */
    private void replaceSurfaceOutput() {
        NativeSurfaceOutput previous = nativeOutput;
        previous.dispose();
        nativeOutput = createSurfaceOutput();
        removeView(previous);
        addView(nativeOutput, 0, new LayoutParams(-1, -1));
        image.nativeFrame = false;
    }

    /** Pause is an intentional producer transition, not a failed experiment.
     * Retire before the service cancels its flight; a fresh View also fences
     * any failure notification already queued on the UI thread. */
    boolean retireGpuForPause() {
        if (!nativeOutput.gpuMode()) return false;
        replaceSurfaceOutput();
        return true;
    }

    boolean rebuildNativeOutput() {
        if (!isShown() || !image.nativeMode) return false;
        replaceSurfaceOutput();
        redraw();
        nativeChanged.run();
        return true;
    }

    // An invalidated flight cannot prove its old texture, but this is not a
    // capability/driver failure. Keep the viewer's Vulkan selection and
    // create a new Surface identity, even when a delayed callback is hidden.
    void gpuInvalidated(NativeSurfaceOutput source) {
        if (source == nativeOutput) rebuildVulkan("stale flight");
    }

    private void rebuildVulkan(String reason) {
        if (getContext().getApplicationContext() instanceof VncApplication app)
            app.diagnostics().log(LogLevel.INFO, "VULKAN", DiagnosticContext.APP, true,
                    "Rebuild Vulkan: " + reason);
        replaceSurfaceOutput();
        if (isShown()) {
            redraw();
            nativeChanged.run();
        }
    }

    void gpuSurfaceChanged(NativeSurfaceOutput source) {
        if (source != nativeOutput) return;
        var key = source.recoveryKey();
        if (key == null || key.equals(recoveredGeometry)) {
            fallbackToCpu("repeated recoverable WSI failure");
            return;
        }
        recoveredGeometry = key;
        rebuildVulkan("recoverable WSI surface change");
    }

    private void gpuFailed(NativeSurfaceOutput source, String reason) {
        if (source == nativeOutput && isShown()) fallbackToCpu(reason);
    }

    private void fallbackToCpu(String reason) {
        image.vulkan.disable();
        if (getContext().getApplicationContext() instanceof VncApplication app)
            app.diagnostics().log(LogLevel.WARN, "VULKAN", DiagnosticContext.APP, true,
                    "Fallback CPU_NATIVE: " + reason);
        replaceSurfaceOutput();
        if (isShown()) {
            redraw();
            nativeChanged.run();
            Toast.makeText(getContext(), R.string.vulkan_fallback, Toast.LENGTH_SHORT).show();
        }
    }

    NativeSurfaceTarget prepareNative(io.github.externalvnc.service.SessionService.Frame delivery, long revision) {
        image.vulkan.bind(delivery.nativeDelivery.rendererRequest(), delivery.epoch, delivery.nativeDelivery.nativeBacking());

        if (nativeOutput.requiresFreshFrame(delivery.epoch, delivery.generation, revision)) replaceSurfaceOutput();
        image.prepareNative(delivery);
        frame.nativeMode(true);
        if (!configureNative()) return null;
        nativeOutput.bindFrame(delivery.epoch, delivery.generation, revision);
        return nativeOutput.target();
    }

    boolean owns(NativeSurfaceTarget target) { return nativeOutput.target() == target; }

    private boolean configureNative() {
        if (!image.nativeMode || frame.showsPattern()) {
            nativeOutput.hide();
            frame.nativeMode(false);
            return false;
        }
        frame.nativeMode(true);
        NativeSurfaceGeometry next = NativeSurfaceGeometry.of(image.viewport(getWidth(), getHeight()),
                getWidth(), getHeight());
        if (next == null) return false;
        next = next.forProfile(image.vulkan.enabled(), image.renderProfile);
        if (nativeOutput.requiresFresh(image.vulkan.enabled(), next)) replaceSurfaceOutput();
        return nativeOutput.configure(next);
    }

    @Override protected void onSizeChanged(int w, int h, int oldw, int oldh) {
        super.onSizeChanged(w, h, oldw, oldh);
        if (image.nativeMode) post(this::redraw);
    }

    /** Handles 180-degree changes which may not trigger a View size callback. */
    void displayChanged(int displayId) {
        if (nativeOutput.displayRotationChanged(displayId)) redraw();
    }

    void redraw() {
        configureNative();
        frame.invalidate();
        cursor.invalidate();
    }
}
