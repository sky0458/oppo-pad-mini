package io.github.externalvnc.service;

import io.github.externalvnc.common.PresentationTimer;
import java.util.concurrent.Executor;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

/** Shared delayed work and snapshot worker for a process's session lifecycle. */
final class SessionExecutors {
    private SessionExecutors() { }

    private static final ScheduledThreadPoolExecutor TIMERS = new ScheduledThreadPoolExecutor(1, task -> {
        Thread thread = new Thread(task, "vnc-session-timers");
        thread.setDaemon(true);
        return thread;
    });
    static final ExecutorService SNAPSHOT_WORKER = Executors.newSingleThreadExecutor(task -> {
        Thread thread = new Thread(task, "vnc-frame-snapshot");
        thread.setDaemon(true);
        return thread;
    });
    static {
        TIMERS.setRemoveOnCancelPolicy(true);
    }

    static SessionService.DelayScheduler delays(Executor target) {
        return (delay, task) -> {
            var future = TIMERS.schedule(() -> target.execute(task), delay, TimeUnit.MILLISECONDS);
            return () -> future.cancel(false);
        };
    }

    static Runnable presentationTimer(long delayNs, Runnable work) {
        return PresentationTimer.schedule(delayNs, work);
    }
}
