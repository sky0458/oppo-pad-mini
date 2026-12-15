package io.github.externalvnc.app;

import android.content.Context;
import android.os.Build;
import android.os.PowerManager;
import android.os.Process;

/** Only called at existing periodic diagnostic cadence; no listeners or extra threads. */
final class SustainedDeviceSample {
    private SustainedDeviceSample() { }

    static String fields(Context context) {
        return " deviceSampleNs=" + System.nanoTime() + " thermalStatus=" + thermal(context)
                + " processCpuMs=" + Process.getElapsedCpuTime()
                + " cpuFrequency=unavailable" + localPolicy(context);
    }

    private static String localPolicy(Context context) {
        if (!(context instanceof VncApplication app) || app.sessions() == null) return "";
        var status = app.sessions().efficiencyStatus();
        return " localThermalPolicy=" + status.mode() + " localThermalCapFps=" + status.presentationCap();
    }

    private static int thermal(Context context) {
        if (Build.VERSION.SDK_INT < 29) return -1;
        try {
            PowerManager power = context.getSystemService(PowerManager.class);
            return power == null ? -1 : power.getCurrentThermalStatus();
        } catch (RuntimeException unavailable) {
            return -1;
        }
    }
}
