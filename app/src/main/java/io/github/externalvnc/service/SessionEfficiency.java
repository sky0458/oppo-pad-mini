package io.github.externalvnc.service;

import io.github.externalvnc.common.EfficiencyStatus;
import io.github.externalvnc.common.EfficiencyStatus.Mode;
import io.github.externalvnc.common.EfficiencyStatus.Thermal;
import java.util.function.Consumer;

/** UI-owned local limit with thermal hysteresis. Only one cooldown callback can be live. */
final class SessionEfficiency {
    static final long COOLDOWN_MS = 30_000;
    private static final long QUIET_NS = 10_000_000_000L;
    private static final int HOT_FPS = 30;
    private final SessionService.DelayScheduler delays;
    private final Consumer<EfficiencyStatus> change;
    private EfficiencyStatus status = new EfficiencyStatus(Thermal.UNKNOWN, Mode.MONITOR_ONLY, 0);
    private Runnable cancel;
    private long generation;

    SessionEfficiency(SessionService.DelayScheduler delays, Consumer<EfficiencyStatus> change) {
        this.delays = delays;
        this.change = change;
    }

    /** Only observer/telemetry cost changes. Decode, presentation and recovery use independent signals. */
    static long observerInterval(boolean synchronizedOutput, boolean foreground, long now, long lastActivity) {
        if (!synchronizedOutput) return 1_000;
        if (!foreground) return 5_000;
        return lastActivity > 0 && now - lastActivity >= QUIET_NS ? 2_000 : 1_000;
    }

    EfficiencyStatus status() { return status; }

    boolean limited() { return status.presentationCap() > 0; }

    int clamp(int configured) {
        return status.presentationCap() == 0 ? configured : Math.min(configured, status.presentationCap());
    }

    void update(Thermal thermal, boolean allowed) {
        if (!allowed) {
            transition(thermal, Mode.MONITOR_ONLY, 0);
            return;
        }
        if (thermal == Thermal.UNKNOWN) {
            transition(thermal, Mode.UNAVAILABLE, 0);
            return;
        }
        if (thermal == Thermal.SEVERE || (thermal == Thermal.MODERATE && status.presentationCap() > 0)) {
            transition(thermal, Mode.HOT, HOT_FPS);
            return;
        }
        if (status.presentationCap() == 0) {
            transition(thermal, Mode.READY, 0);
            return;
        }
        if (status.mode() == Mode.COOLING) {
            publish(thermal, Mode.COOLING, HOT_FPS);
            return;
        }
        transition(thermal, Mode.COOLING, HOT_FPS);
        long token = generation;
        cancel = delays.schedule(COOLDOWN_MS, () -> cool(token));
    }

    private void cool(long token) {
        if (token == generation && status.mode() == Mode.COOLING)
            transition(status.thermal(), Mode.READY, 0);
    }

    private void transition(Thermal thermal, Mode mode, int cap) {
        generation++;
        if (cancel != null) cancel.run();
        cancel = null;
        publish(thermal, mode, cap);
    }

    private void publish(Thermal thermal, Mode mode, int cap) {
        var updated = new EfficiencyStatus(thermal, mode, cap);
        if (updated.equals(status)) return;
        status = updated;
        change.accept(updated);
    }
}
