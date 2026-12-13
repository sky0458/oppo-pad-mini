package io.github.externalvnc.repo.manager.rfb;

import io.github.externalvnc.common.FrameDelivery.PresentationRoute;
import org.junit.Test;
import static org.junit.Assert.assertTrue;

public class NativeRouteMetricsTest {
    @Test public void admissionReasonsPreserveOrdinaryTotalAndSeparateUnroutedFailures() {
        var metrics = new NativeRouteMetrics();
        metrics.failed(null);
        metrics.selected(PresentationRoute.UI_SPECIAL);
        metrics.selected(PresentationRoute.UI_OUTPUT_UNBOUND);
        metrics.failed(PresentationRoute.UI_OUTPUT_UNBOUND);
        metrics.selected(PresentationRoute.UI_BASELINE_PENDING);
        metrics.selected(PresentationRoute.UI_ORDINARY);
        metrics.selected(PresentationRoute.WORKER);
        metrics.failed(PresentationRoute.WORKER);
        String report = metrics.report();
        assertTrue(report.contains("nativeWorkerRoutes=1 uiNativePreparationCalls=4 ordinaryUiNativePreparationCalls=3"));
        assertTrue(report.contains("ordinaryUiBaselinePending=1 ordinaryUiOutputUnbound=1"));
        assertTrue(report.contains("nativeFailedBeforeRoute=1 nativeFailedAfterUiRoute=1 nativeFailedAfterWorkerRoute=1"));
    }
}
