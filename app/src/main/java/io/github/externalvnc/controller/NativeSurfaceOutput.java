package io.github.externalvnc.controller;

import android.content.Context;
import android.graphics.PixelFormat;
import android.os.Handler;
import android.os.Looper;
import android.view.Display;
import android.view.Surface;
import android.view.SurfaceHolder;
import android.view.SurfaceView;
import android.widget.FrameLayout;
import io.github.externalvnc.app.VncApplication;
import io.github.externalvnc.common.DiagnosticContext;
import io.github.externalvnc.common.LogLevel;
import java.util.function.BiConsumer;
import java.util.function.Consumer;

/**
 * Exactly one CPU or Vulkan producer owns its BufferQueue; no full Java bitmap or RenderThread
 * read/write alias. UI configures; the presentation worker alone posts. Every new
 * surface/crop identity requires a fresh baseline before incremental updates.
 */
final class NativeSurfaceOutput extends SurfaceView implements SurfaceHolder.Callback {
    private NativeSurfaceGeometry geometry;
    private int bufferWidth, bufferHeight, bufferFormat;
    private boolean ready, published;
    private NativeSurfaceTarget target;
    private FrameIdentity frameIdentity;
    private VulkanDisplayIdentity displayIdentity;

    private record FrameIdentity(long epoch, long generation, long revision) {
        boolean matches(long nextEpoch, long nextGeneration, long nextRevision) {
            return epoch == nextEpoch && generation == nextGeneration && revision == nextRevision;
        }
    }
    private final boolean gpu;
    private final Consumer<NativeSurfaceOutput> changed;
    private final BiConsumer<NativeSurfaceOutput, String> failed;
    private final Consumer<NativeSurfaceOutput> invalidated;
    private final Consumer<NativeSurfaceOutput> recoverable;
    record RecoveryKey(long epoch, long generation) { }

    RecoveryKey recoveryKey() {
        return frameIdentity == null ? null : new RecoveryKey(frameIdentity.epoch(), frameIdentity.generation());
    }

    NativeSurfaceOutput(Context context, boolean gpu, Consumer<NativeSurfaceOutput> changed,
                        BiConsumer<NativeSurfaceOutput, String> failed, Consumer<NativeSurfaceOutput> invalidated) {
        this(context, gpu, changed, failed, invalidated, invalidated);
    }

    NativeSurfaceOutput(Context context, boolean gpu, Consumer<NativeSurfaceOutput> changed,
                        BiConsumer<NativeSurfaceOutput, String> failed, Consumer<NativeSurfaceOutput> invalidated,
                        Consumer<NativeSurfaceOutput> recoverable) {
        super(context);
        this.recoverable = recoverable;
        this.gpu = gpu;
        this.changed = changed;
        this.failed = failed;
        this.invalidated = invalidated;
        setVisibility(GONE);
        setClickable(false);
        getHolder().setFormat(PixelFormat.RGBA_8888);
        getHolder().addCallback(this);
    }

    boolean gpuMode() { return gpu; }

    /** A GPU View may publish at most one producer identity for its lifetime. */
    boolean requiresFresh(boolean requestedGpu, NativeSurfaceGeometry next) {
        return gpu != requestedGpu || gpu && published
                && (target == null || target.isRetired() || !next.equals(geometry) || rotationChanged());
    }

    private boolean rotationChanged() {
        return gpu && displayIdentity != null && displayIdentity.differs(getDisplay());
    }

    boolean displayRotationChanged(int displayId) {
        Display display = getDisplay();
        return gpu && published && display != null && display.getDisplayId() == displayId
                && displayIdentity != null && displayIdentity.differs(display);
    }

    boolean requiresFreshFrame(long epoch, long generation, long revision) {
        return gpu && frameIdentity != null && !frameIdentity.matches(epoch, generation, revision);
    }

    void bindFrame(long epoch, long generation, long revision) {
        if (gpu && frameIdentity == null) frameIdentity = new FrameIdentity(epoch, generation, revision);
    }

    boolean configure(NativeSurfaceGeometry next) {
        if (next == null) return false;
        if (next.equals(geometry) && getVisibility() == VISIBLE) return ready() && target != null;
        retireTarget();
        boolean bufferChanged = geometry == null || geometry.bufferWidth() != next.bufferWidth()
                || geometry.bufferHeight() != next.bufferHeight();
        geometry = next;
        FrameLayout.LayoutParams layout = new FrameLayout.LayoutParams(next.outputWidth(), next.outputHeight());
        layout.leftMargin = next.left();
        layout.topMargin = next.top();
        setLayoutParams(layout);
        if (bufferChanged) {
            ready = false;
            getHolder().setFixedSize(next.bufferWidth(), next.bufferHeight());
        }
        setVisibility(VISIBLE);
        publishTarget();
        changed.accept(this);
        // The lease was captured before this output revision existed.
        return false;
    }

    private boolean ready() {
        return ready && geometry != null && bufferWidth == geometry.bufferWidth()
                && bufferHeight == geometry.bufferHeight() && getHolder().getSurface().isValid();
    }

    NativeSurfaceTarget target() { return target; }

    private void publishTarget() {
        if (target != null || !ready() || gpu && published) return;
        Surface output = getHolder().getSurface();
        target = gpu ? createGpuTarget(output, geometry) : new NativeSurfaceTarget(output, geometry);
        published = true;
    }

    private NativeSurfaceTarget createGpuTarget(Surface output, NativeSurfaceGeometry crop) {
        Handler ui = new Handler(Looper.getMainLooper());
        displayIdentity = VulkanDisplayIdentity.capture(getDisplay());
        Consumer<String> log = geometryLogger(crop, displayIdentity);
        long stagingBytes = VulkanOpenPolicy.requestedCapacity(crop.width(), crop.height());
        var producer = new LazyVulkanOutput(crop, stagingBytes,
                request -> VulkanSurfaceSession.open(output, crop, stagingBytes, log, request),
                reason -> ui.post(() -> failed.accept(this, reason)),
                () -> ui.post(() -> invalidated.accept(this)), log, VulkanSurfaceSession::available,
                () -> ui.post(() -> recoverable.accept(this)));
        return new NativeSurfaceTarget(output, crop, producer);
    }

    private Consumer<String> geometryLogger(NativeSurfaceGeometry crop, VulkanDisplayIdentity identity) {
        if (!(getContext().getApplicationContext() instanceof VncApplication app)) return ignored -> { };
        // Capture immutable UI values here; the worker must never read a View.
        String prefix = "displayId=" + identity.displayId() + " displayRotation=" + identity.rotation()
                + " crop=" + crop.x() + "," + crop.y() + "," + crop.width() + "x" + crop.height()
                + " viewport=" + crop.left() + "," + crop.top() + "," + crop.outputWidth() + "x" + crop.outputHeight();
        return detail -> app.diagnostics().log(LogLevel.INFO, "VULKAN", DiagnosticContext.APP,
                true, prefix + " " + detail);
    }

    void dispose() {
        retireTarget();
        getHolder().removeCallback(this);
        ready = false;
    }

    private void retireTarget() {
        var previous = target;
        if (previous == null) return;
        previous.stopAdmission();
        target = null;
        previous.retire();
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
        // A duplicate size/format notification inside the same Surface lifecycle
        // is not a new producer. surfaceCreated always retires the prior identity.
        if (gpu && target != null && !target.isRetired() && width == bufferWidth
                && height == bufferHeight && format == bufferFormat && !rotationChanged()) return;
        retireTarget();
        bufferWidth = width;
        bufferHeight = height;
        bufferFormat = format;
        ready = true;
        publishTarget();
        changed.accept(this);
    }

    @Override public void surfaceDestroyed(SurfaceHolder holder) {
        retireTarget();
        ready = false;
        changed.accept(this);
    }
}
