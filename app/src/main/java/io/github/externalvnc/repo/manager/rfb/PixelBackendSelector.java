package io.github.externalvnc.repo.manager.rfb;

import io.github.externalvnc.common.BusinessException;
import io.github.externalvnc.common.DesktopEvents;
import io.github.externalvnc.common.FramePipelineProgress;
import io.github.externalvnc.common.LogLevel;
import io.github.externalvnc.common.OperationIdentity;
import io.github.externalvnc.common.SessionMetrics;
import io.github.externalvnc.repo.manager.rfb.codec.DecodeContext;
import io.github.externalvnc.repo.manager.rfb.codec.NativeWireSession;
import java.io.IOException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.function.BooleanSupplier;

/** Backend chosen once before SetPixelFormat/SetEncodings or any pixel protocol state. */
final class PixelBackendSelector {
    private static final long PIXELS = 160L * 1024 * 1024;
    private static final long CODEC = 64L * 1024 * 1024;
 
    enum Policy { JAVA_REFERENCE, NATIVE_REQUIRED, AUTO }

    private final FramebufferState geometry;
    private final DesktopEvents listener;
    private final FramePipelineProgress pipeline;
    private final SessionMetrics metrics;
    private final PixelResourceHandoff handoff;
    private final BooleanSupplier cancelled;
    private final ScheduledExecutorService timers;

    PixelBackendSelector(FramebufferState geometry, DesktopEvents listener, FramePipelineProgress pipeline,
                         SessionMetrics metrics, PixelResourceHandoff handoff, BooleanSupplier cancelled,
                         ScheduledExecutorService timers) {
        this.geometry = geometry;
        this.listener = listener;
        this.pipeline = pipeline;
        this.metrics = metrics;
        this.handoff = handoff;
        this.cancelled = cancelled;
        this.timers = timers;
    }

    PixelDataPlane select(PixelDataPlane reference, DecodeContext context, int width, int height) throws IOException {
        FramebufferState.checkedPixels(width, height);
        Policy policy = Policy.valueOf(System.getProperty("externalvnc.pixelBackend", "AUTO"));
        if (policy == Policy.JAVA_REFERENCE) return reference(policy, reference, "explicit");
        if (!listener.usesNativeFrameDelivery()) return unavailable(policy, reference, "output-not-native-capable");
        var id = listener.sessionIdentity();
        if (id == null || id.logicalSessionId() <= 0 || id.transportEpoch() <= 0)
            return unavailable(policy, reference, "missing-session-identity");
        return openNative(policy, reference, context, width, height, id);
    }

    private PixelDataPlane openNative(Policy policy, PixelDataPlane reference, DecodeContext context,
                                      int width, int height, OperationIdentity.SessionIdentity id) throws IOException {
        Object reservation = new Object();
        handoff.enter(reservation, cancelled);
        NativeWireSession wire = null;
        boolean transferred = false;
        boolean surface = listener.usesNativeSurfaceDelivery();
        int stride = surface ? 0 : width * Integer.BYTES;
        boolean requestSharedArena = surface && listener.rendererRequest().triesMapped();
        try {
            var store = NativeStorePolicy.select(width, height, stride, PIXELS);
            wire = NativeWireSession.open(id.logicalSessionId(), id.transportEpoch(), geometry.generation() + 1,
                    width, height, 64, store.height, stride, PIXELS, CODEC,
                    context.pixelFormat(), context.appleServer(), pipeline::nowNs, context.progress(), store.incremental, requestSharedArena);
            if (wire == null) return unavailable(policy, reference, "ABI-format-budget-or-owner-rejected");
            if (cancelled.getAsBoolean()) throw PixelResourceHandoff.retired();
            var selected = new NativePixelDataPlane(wire, geometry, listener, pipeline, metrics, handoff,
                    reservation, id.transportEpoch(), context.appleServer() ? timers : null);
            reportNative(policy, surface, store, wire, id.transportEpoch(), geometry.generation() + 1);
            transferred = true;
            return selected;
        } finally {
            if (!transferred) {
                try { if (wire != null) wire.close(); }
                finally { handoff.release(reservation); }
            }
        }
    }

    private void reportNative(Policy policy, boolean surface, NativeStorePolicy store, NativeWireSession wire,
                              long transport, long generation) {
        listener.onDiagnostic(LogLevel.INFO, "CODEC", "pixelBackend=NATIVE policy=" + policy
                + " canonicalOwner=NATIVE javaCanonicalBytes=0 tile=64x" + store.height
                + " storePolicy=" + store + " codecPolicy=" + wire.codecPolicy()
                + " output=" + (surface ? "NATIVE_WINDOW" : "DIRECT_BUFFER")
                + " arenaPhase=TRANSPORT_OPEN transport=" + transport + " geometryGeneration=" + generation
                + " " + wire.arenaAdmission().fields());
    }

    private PixelDataPlane unavailable(Policy policy, PixelDataPlane reference, String reason) {
        if (policy == Policy.NATIVE_REQUIRED) {
            listener.onDiagnostic(LogLevel.ERROR, "CODEC", "pixelBackend=NATIVE rejected reason=" + reason);
            throw new BusinessException(BusinessException.Code.FRAMEBUFFER_MEMORY_LIMIT,
                    new IllegalStateException("Native required: " + reason));
        }
        return reference(policy, reference, reason);
    }

    private PixelDataPlane reference(Policy policy, PixelDataPlane reference, String reason) {
        listener.onDiagnostic(LogLevel.INFO, "CODEC", "pixelBackend=JAVA_REFERENCE policy=" + policy + " reason=" + reason);
        return reference;
    }
}
