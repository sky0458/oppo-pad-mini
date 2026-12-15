package io.github.externalvnc.service;

import io.github.externalvnc.common.BusinessException;
import io.github.externalvnc.common.TrafficControlMode;
import io.github.externalvnc.common.RemoteDisplay;
import io.github.externalvnc.common.EncodingSwitchEvent;
import io.github.externalvnc.common.FrameRefreshState;
import io.github.externalvnc.common.ConnectionHealth;
import io.github.externalvnc.common.DesktopEvents;
import io.github.externalvnc.common.DiagnosticContext;
import io.github.externalvnc.common.FrameMetadata;
import io.github.externalvnc.common.FramePipelineProgress;
import io.github.externalvnc.common.FrameRegion;
import io.github.externalvnc.common.LogLevel;
import io.github.externalvnc.common.InputDiagnostics;
import io.github.externalvnc.common.OperationIdentity;
import io.github.externalvnc.common.RendererRequest;
import io.github.externalvnc.common.RemoteResolution;
import io.github.externalvnc.common.ResolutionEvidence;
import io.github.externalvnc.common.SessionMetrics;
import io.github.externalvnc.common.TransportProgress;
import io.github.externalvnc.domain.DisplayScopeController;
import java.util.List;
import java.util.concurrent.Executor;
import java.util.concurrent.TimeUnit;
import java.util.function.LongSupplier;

/** Owns callbacks, frame delivery and diagnostic identity for one transport epoch. */
abstract class SessionTransportEvents implements DesktopEvents {
    final long epoch, logicalId;
    final SessionMetrics metrics;
    final FramePipelineProgress pipeline;
    final FramePerformanceCollector performance = new FramePerformanceCollector();
    final SessionCursor cursor;
    volatile long generation;
    volatile TransportProgress progress;
    volatile boolean inputCongested, validatedFrame, appleServer;
    boolean manualReconnect;
    BusinessException error;
    private long fallbackSequence;
    private volatile long closedAtNs = -1;
    private final Executor ui;
    private final SessionService.DiagnosticLog log;
    private final LongSupplier clock;
    private final SessionTrafficOrchestrator traffic;
    private final DisplayScopeController scope;
    private final SessionDisplayController displays;
    private final SessionOutputState outputState;
    private final RendererRequest rendererRequest;

    SessionTransportEvents(long logicalId, long epoch, Executor ui, LongSupplier clock,
                           SessionService.DiagnosticLog log, SessionTrafficOrchestrator traffic,
                           DisplayScopeController scope, SessionDisplayController displays, SessionOutputState outputState,
                           RendererRequest rendererRequest) {
        this.logicalId = logicalId;
        this.epoch = epoch;
        this.ui = ui;
        this.log = log;
        this.clock = clock;
        this.traffic = traffic;
        this.scope = scope;
        this.displays = displays;
        this.outputState = outputState;
        this.rendererRequest = rendererRequest;
        metrics = new SessionMetrics(clock);
        pipeline = new FramePipelineProgress(epoch, clock);
        cursor = new SessionCursor(ui, this::cursorObserver, metrics.interaction(), clock);
    }

    abstract boolean isCurrent();
    abstract FrameDeliveryCoordinator output();
    abstract SessionPresentation presentation();
    abstract boolean liveRecovery(OperationIdentity identity);
    abstract boolean acceptsFrame(SessionService.Frame frame);
    abstract ResolutionEvidence resolutionEvidence();
    abstract void transportChanged();
    abstract void transportHealth(ConnectionHealth health);
    abstract boolean refreshState(FrameRefreshState next);
    String foregroundFields() { return "foreground=true bgAgeMs=-1"; }

    @Override public SessionMetrics metrics() { return metrics; }
    @Override public OperationIdentity.SessionIdentity sessionIdentity() {
        return new OperationIdentity.SessionIdentity(logicalId, epoch);
    }
    @Override public FramePipelineProgress pipelineProgress() { return pipeline; }

    final void postCurrent(Runnable delivery) {
        ui.execute(() -> {
            if (isCurrent()) delivery.run();
        });
    }

    @Override public boolean usesFrameRegions() { return isCurrent() && output() != null; }
    private RemoteResolution lastResolution;

    @Override public void onResolutionChanged() {
        postCurrent(() -> {
            var evidence = resolutionEvidence();
            var resolution = evidence.transaction();
            if (!resolution.equals(lastResolution)) {
                lastResolution = resolution;
                if (resolution.target() != null) log.accept(LogLevel.INFO, "RESOLUTION", diagnosticContext(), true,
                        "event=RESOLUTION phase=" + resolution.phase() + " target=" + resolution.target()
                                + " original=" + resolution.original() + " actual=" + evidence.width() + "x"
                                + evidence.height() + " responseStatus=" + evidence.serverStatus()
                                + " extended=" + evidence.extendedObserved() + " apple=" + evidence.apple());
            }
            transportChanged();
        });
    }

    @Override public boolean usesFrameCapture() { return true; }
    @Override public boolean usesNativeFrameDelivery() { return outputState.nativeSurfaceCapable(); }
    @Override public boolean usesNativeSurfaceDelivery() { return outputState.nativeSurfaceCapable(); }

    @Override public RendererRequest rendererRequest() { return rendererRequest; }

    final void runReader(Runnable run, Runnable terminated) {
        if (!isCurrent()) return;
        try {
            run.run();
        } catch (RuntimeException error) {
            onError(new BusinessException(BusinessException.Code.INTERNAL_ERROR, error));
        } finally {
            postTermination(terminated);
        }
    }

    static void updateOutputProgress(SessionTransportEvents events, long now, boolean wake) {
        if (events == null) return;
        events.outputState.publish(events.pipeline, now);
        if (wake) events.presentation().visibility(events.outputState.canPresent());
    }

    final void frameDrawn(FrameSyncCoordinator sync, long drawnEpoch, long drawnGeneration, long sequence,
                          long drawNs, long decodedAtNs, long revision) {
        if (epoch != drawnEpoch || generation != drawnGeneration || revision != outputState.revision()) return;
        // A reused Java bitmap can prove a new output binding. This is not
        // physical scanout or input-to-screen evidence.
        if (sequence > 0 && sequence <= sync.appliedSequence())
            outputState.recordInputProof(revision, epoch, generation);
        presentation().onDrawn(drawnGeneration, revision, sequence, drawNs, decodedAtNs);
    }

    static InputDiagnostics interactionDiagnostics(SessionTransportEvents events) {
        return events == null ? null : events.metrics.interaction();
    }

    final void resetRenderQueue() {
        metrics.renderQueue(0, 0);
        pipeline.recordRenderQueueState(0, 0);
    }

    @Override public void onFrameAvailable(long nextGeneration, boolean priority) {
        if (!isCurrent() || generation != nextGeneration) return;
        if (pipeline.hasTrustedFramebuffer()) validatedFrame = true;
        presentation().request(priority);
    }

    @Override public void onFrame(int w, int h, int[] pixels) { onFrameRegions(w, h, null, pixels); }

    @Override public void onFrameRegions(int w, int h, List<FrameRegion> regions, int[] pixels) {
        onValidatedFrame(generation, ++fallbackSequence, w, h, regions, pixels);
    }

    @Override public void onValidatedFrame(long gen, long sequence, int w, int h,
                                           List<FrameRegion> regions, int[] pixels) {
        onValidatedFrame(gen, sequence, w, h, regions, pixels, false);
    }

    @Override public void onValidatedFrame(long gen, long sequence, int w, int h,
                                           List<FrameRegion> regions, int[] pixels, boolean pixelsOwned) {
        onValidatedFrame(presentation().legacyMetadata(gen, sequence, w, h, regions), w, h, regions, pixels, pixelsOwned);
    }

    @Override public void onValidatedFrame(FrameMetadata meta, int w, int h,
                                           List<FrameRegion> regions,
                                           int[] pixels, boolean pixelsOwned) {
        if (!presentation().recordLegacy(meta, this::liveRecovery)) return;
        validatedFrame = true;
        FrameDeliveryCoordinator target = output();
        if (isCurrent() && target != null) {
            target.enqueue(epoch, generation, meta, w, h, regions, pixels, pixelsOwned,
                    metrics, pipeline, () -> output() == target && isCurrent(),
                    this::acceptsFrame);
        }
    }

    @Override public void onTransportProgress(TransportProgress snapshot) { progress = snapshot; }

    boolean readingWithProgress() {
        TransportProgress observed = progress;
        return observed != null && observed.messageAgeMs() >= 0
                && observed.readAgeMs() >= 0 && observed.readAgeMs() < 15_000;
    }

    @Override public void onPointerMoved(int x, int y, int w, int h) { cursor.move(x, y); }

    private SessionService.Observer cursorObserver() {
        FrameDeliveryCoordinator delivery = output();
        return isCurrent() && delivery != null ? delivery.observer : null;
    }

    @Override public void onInputBacklog() {
        inputCongested = true;
        postCurrent(this::transportChanged);
    }

    @Override public void onHealthChanged(ConnectionHealth next) {
        postCurrent(() -> {
            transportHealth(next);
            onDiagnostic(next == ConnectionHealth.STALLED ? LogLevel.WARN : LogLevel.INFO,
                    "HEALTH", "State=" + next);
            transportChanged();
        });
    }

    @Override public void onFrameRefreshState(FrameRefreshState next) {
        postCurrent(() -> {
            if (!refreshState(next)) return;
            FrameDeliveryCoordinator delivery = output();
            if (delivery != null) delivery.observer.onFrameRefreshState(next);
            transportChanged();
        });
    }

    @Override public void onRemoteDisplaysChanged(List<RemoteDisplay> layout, boolean canSwitch) {
        postCurrent(() -> {
            scope.onRemoteDisplaysChanged(layout, canSwitch);
            displays.layouts(layout, canSwitch);
            FrameDeliveryCoordinator delivery = output();
            if (delivery != null) delivery.observer.onDisplaysChanged();
            transportChanged();
        });
    }

    @Override public void onEncodingSwitchEvent(EncodingSwitchEvent event) {
        if (event == null) return;
        postCurrent(() -> {
            traffic.onEncodingSwitchEvent(event, logicalId, epoch,
                    generation, clock.getAsLong());
        });
    }

    @Override public void onApplePushStatusChanged(TrafficControlMode.ApplePushStatus status) {
        postCurrent(() -> traffic.onApplePushStatusChanged(status, clock.getAsLong()));
    }

    @Override public void onFramebufferGeometryChanged(int w, int h, Long activeDisplayId) {
        postCurrent(() -> {
            if (SessionTelemetry.handleGeometry(scope, traffic, w, h, activeDisplayId,
                    logicalId, epoch, generation, outputState.revision(), clock.getAsLong(), this::onDiagnostic))
                transportChanged();
        });
    }

    @Override public void onAppleDisplayLayout(long evidenceGeneration, Long activeDisplayId) {
        postCurrent(() -> {
            if (generation != evidenceGeneration) return;
            displays.observe(evidenceGeneration, activeDisplayId);
        });
    }

    @Override public void onError(BusinessException problem) { error = problem; }
    @Override public void onTransportClose(io.github.externalvnc.common.TransportClose close) {
        closedAtNs = clock.getAsLong();
        logTimeline("TRANSPORT_END", closedAtNs, "result=" + (close.code() == null ? "CLOSED" : close.code())
                        + " reason=" + close.reason() + " requested=" + close.requested()
                        + " source=" + close.closeSource()
                        + " exception=" + close.exceptionType() + " detail=" + close.detail()
                        + " rxAgeMs=" + close.rxAgeMs() + " txAgeMs=" + close.txAgeMs()
                        + " " + foregroundFields());
    }
    @Override public void onDisconnected() { } // The reader wrapper publishes termination after runBlocking returns.
    @Override public void onDiagnostic(LogLevel level, String message) { onDiagnostic(level, "RFB", message); }
    @Override public void onDiagnostic(LogLevel level, String category, String message) {
        String settings = "NATIVE_PLANE".equals(category) || "NATIVE_SOAK".equals(category)
                ? metrics.timings().renderSettings() : "";
        log.accept(level, category, diagnosticContext(), false, message + settings);
    }

    void recordClosed(BusinessException failure) {
        if (closedAtNs >= 0) return;
        logTimeline("TRANSPORT_END", clock.getAsLong(),
                "source=ui result=" + (failure == null ? "CLOSED" : failure.code()));
    }

    void postTermination(Runnable action) {
        long returnedAt = clock.getAsLong();
        logTimeline("READER_RETURN", returnedAt, "closeToReturnMs=" + elapsedMs(closedAtNs, returnedAt));
        long submittedAt = clock.getAsLong();
        logTimeline("TRANSPORT_END_ENQUEUED", submittedAt, "");
        ui.execute(() -> {
            long consumedAt = clock.getAsLong();
            logTimeline("TRANSPORT_END_CONSUMED", consumedAt,
                    "queueMs=" + elapsedMs(submittedAt, consumedAt) + " current=" + isCurrent());
            action.run();
        });
    }

    private void logTimeline(String event, long now, String detail) {
        log.accept(LogLevel.INFO, "CONNECT", diagnosticContext(), true,
                "event=" + event + " monoNs=" + now + " " + detail);
    }

    private static long elapsedMs(long start, long end) {
        return start < 0 ? -1 : TimeUnit.NANOSECONDS.toMillis(Math.max(0, end - start));
    }

    DiagnosticContext diagnosticContext() {
        return new DiagnosticContext(logicalId, epoch, generation);
    }
}
