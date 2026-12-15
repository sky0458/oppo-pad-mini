package io.github.externalvnc.app;

import android.content.Context;
import android.os.Build;
import android.os.PowerManager;
import androidx.annotation.RequiresApi;
import io.github.externalvnc.common.EfficiencyStatus.Thermal;
import java.util.function.Consumer;

/** Android process-lifetime signal; the platform only invokes us on state change. */
final class AndroidThermalMonitor {
    private final PowerManager power;
    private final Consumer<Thermal> sink;
    private Thermal latest = Thermal.UNKNOWN;

    AndroidThermalMonitor(Context context, Consumer<Thermal> sink) {
        power = context.getSystemService(PowerManager.class);
        this.sink = sink;
    }

    void start() {
        if (Build.VERSION.SDK_INT >= 29 && power != null) startSupported();
    }

    @RequiresApi(29)
    private void startSupported() {
        try {
            power.addThermalStatusListener(ignored -> refresh());
            refresh();
        } catch (RuntimeException unavailable) {
            // A vendor that refuses the platform signal must not enable a cap.
            sink.accept(Thermal.UNKNOWN);
        }
    }

    @RequiresApi(29)
    private void refresh() {
        try {
            latest = level(power.getCurrentThermalStatus());
        } catch (RuntimeException unavailable) {
            latest = Thermal.UNKNOWN;
        }
        sink.accept(latest);
    }

    Thermal latest() { return latest; }

    private static Thermal level(int value) {
        return switch (value) {
            case PowerManager.THERMAL_STATUS_NONE -> Thermal.NORMAL;
            case PowerManager.THERMAL_STATUS_LIGHT -> Thermal.LIGHT;
            case PowerManager.THERMAL_STATUS_MODERATE -> Thermal.MODERATE;
            case PowerManager.THERMAL_STATUS_SEVERE, PowerManager.THERMAL_STATUS_CRITICAL,
                 PowerManager.THERMAL_STATUS_EMERGENCY, PowerManager.THERMAL_STATUS_SHUTDOWN -> Thermal.SEVERE;
            default -> Thermal.UNKNOWN;
        };
    }
}
