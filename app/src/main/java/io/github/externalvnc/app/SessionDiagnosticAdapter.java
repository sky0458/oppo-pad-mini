package io.github.externalvnc.app;

import android.content.Context;
import android.os.Debug;
import io.github.externalvnc.BuildConfig;
import io.github.externalvnc.common.DiagnosticContext;
import io.github.externalvnc.common.LogLevel;
import io.github.externalvnc.service.SessionService;

/** Android platform diagnostic bridge. No session policy or lifecycle ownership. */
final class SessionDiagnosticAdapter implements SessionService.DiagnosticLog {
    private final Context context;
    private final AppLog diagnostics;

    SessionDiagnosticAdapter(Context context, AppLog diagnostics) {
        this.context = context;
        this.diagnostics = diagnostics;
    }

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
        }
        diagnostics.log(level, category, identity, essential, message);
    }

    private static String artStat(String name) {
        String value = Debug.getRuntimeStat(name);
        return value == null ? "N/A" : value;
    }
}
