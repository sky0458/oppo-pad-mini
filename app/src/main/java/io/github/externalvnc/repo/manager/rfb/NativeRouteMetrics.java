package io.github.externalvnc.repo.manager.rfb;

import io.github.externalvnc.common.FrameDelivery.PresentationRoute;
import java.util.concurrent.atomic.AtomicLong;

/** Cumulative transport observations. Route selection precedes preparation.
 * A failed lease may have been retired before any route was selected. */
final class NativeRouteMetrics {
    private final AtomicLong worker = new AtomicLong(), ui = new AtomicLong(), ordinary = new AtomicLong();
    private final AtomicLong baseline = new AtomicLong(), unbound = new AtomicLong();
    private final AtomicLong beforeRoute = new AtomicLong(), afterUi = new AtomicLong(), afterWorker = new AtomicLong();

    void selected(PresentationRoute route) {
        if (route == PresentationRoute.WORKER) {
            worker.incrementAndGet();
            return;
        }
        ui.incrementAndGet();
        if (route == PresentationRoute.UI_SPECIAL) return;
        ordinary.incrementAndGet();
        if (route == PresentationRoute.UI_BASELINE_PENDING) baseline.incrementAndGet();
        if (route == PresentationRoute.UI_OUTPUT_UNBOUND) unbound.incrementAndGet();
    }

    void failed(PresentationRoute route) {
        if (route == null) beforeRoute.incrementAndGet();
        else if (route == PresentationRoute.WORKER) afterWorker.incrementAndGet();
        else afterUi.incrementAndGet();
    }

    String report() {
        return " nativeWorkerRoutes=" + worker.get() + " uiNativePreparationCalls=" + ui.get()
                + " ordinaryUiNativePreparationCalls=" + ordinary.get()
                + " ordinaryUiBaselinePending=" + baseline.get() + " ordinaryUiOutputUnbound=" + unbound.get()
                + " nativeFailedBeforeRoute=" + beforeRoute.get() + " nativeFailedAfterUiRoute=" + afterUi.get()
                + " nativeFailedAfterWorkerRoute=" + afterWorker.get();
    }
}
