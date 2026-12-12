package io.github.externalvnc.common;

import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

/** One process-wide presentation wake queue, separate from session timers and UI. */
public final class PresentationTimer {
    private PresentationTimer() { }

    private static final ScheduledThreadPoolExecutor TIMER = new ScheduledThreadPoolExecutor(1, task -> {
        Thread thread = new Thread(task, "vnc-presentation-timer");
        thread.setDaemon(true);
        return thread;
    });
    static { TIMER.setRemoveOnCancelPolicy(true); }

    public static Runnable schedule(long delayNs, Runnable work) {
        var future = TIMER.schedule(work, delayNs, TimeUnit.NANOSECONDS);
        return () -> future.cancel(false);
    }
}
