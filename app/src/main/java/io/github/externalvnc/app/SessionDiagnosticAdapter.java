package io.github.externalvnc.app;

import android.content.Context;
import android.os.Debug;
import io.github.externalvnc.BuildConfig;
import io.github.externalvnc.common.DiagnosticContext;
import io.github.externalvnc.common.LogLevel;
import io.github.externalvnc.common.RendererRequest;
import io.github.externalvnc.service.SessionService;

import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.Set;

/** Application diagnostics and cold request input, not session or lifecycle ownership. */
final class SessionDiagnosticAdapter implements SessionService.DiagnosticLog {
    private static final Set<String> NETWORK_EVENTS = Collections.unmodifiableSet(new HashSet<>(Arrays.asList(
            "event=APP_BACKGROUNDED", "event=APP_FOREGROUNDED", "event=TRANSPORT_END",
            "event=DEFAULT_NETWORK_CHANGED", "event=RECONNECT",
            "event=FOREGROUND_PROBE", "event=FOREGROUND_RECOVERED")));
    private final Context context;
    private final AppLog diagnostics;
    private final java.util.function.Supplier<RendererRequest> renderer;

    SessionDiagnosticAdapter(Context context, AppLog diagnostics, java.util.function.Supplier<RendererRequest> renderer) {
        this.context = context;
        this.diagnostics = diagnostics;
        this.renderer = renderer;
    }

    @Override public RendererRequest rendererRequest() { return renderer.get(); }

    @Override public void accept(LogLevel level, String category, String message) {
        diagnostics.log(level, category, message);
    }

    @Override public boolean includes(LogLevel level) {
        return diagnostics.level().includes(level);
    }

    @Override public long presenterThreadCpuNs() {
        return includes(LogLevel.DEBUG) ? Debug.threadCpuTimeNanos() : -1;
    }

    @Override public boolean frameTraceEnabled() {
        return BuildConfig.RESOLUTION_DIAGNOSTIC && diagnostics.level() == LogLevel.DEBUG;
    }

    @Override public void accept(LogLevel level, String category, DiagnosticContext identity,
                                 boolean essential, String message) {
        if ("FRAME_PERFORMANCE".equals(category) && includes(level)) {
            message += " nativeHeapBytes=" + Debug.getNativeHeapAllocatedSize()
                    + " artGcCount=" + artStat("art.gc.gc-count")
                    + " artGcTimeMs=" + artStat("art.gc.gc-time")
                    + SustainedDeviceSample.fields(context);
        } else if ("CONNECT".equals(category) && includes(level) && isNetworkEvent(message)) {
            message += NetworkDiagnosticSample.fields(context);
        }
        diagnostics.log(level, category, identity, essential, message);
    }

    private static boolean isNetworkEvent(String message) {
        if (message == null) return false;
        int end = message.indexOf(' ');
        String token = end > 0 ? message.substring(0, end) : message;
        return NETWORK_EVENTS.contains(token);
    }

    private static String artStat(String name) {
        String value = Debug.getRuntimeStat(name);
        return value == null ? "N/A" : value;
    }
}
