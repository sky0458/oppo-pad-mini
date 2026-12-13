package io.github.externalvnc.service;

import io.github.externalvnc.common.DiagnosticContext;
import io.github.externalvnc.domain.ReconnectBudget;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import java.util.function.LongSupplier;

/** Owns the retry alarm on the UI dispatcher and parks automatic retries while the app is backgrounded. */
final class SessionRetrySchedule {
    private static final long FOREGROUND_PROBE_MS = 3_000L;
    private static final long FOREGROUND_RECOVERY_WINDOW_MS = 15_000L;
    @FunctionalInterface
    interface Lifecycle { void log(String event, DiagnosticContext context, String detail); }

    record Plan(DiagnosticContext context, long dueNs, boolean manual) { }

    private final ReconnectBudget budget;
    private final SessionService.DelayScheduler delays;
    private final LongSupplier clock;
    private final Lifecycle lifecycle;
    private final Runnable retry;
    private Plan pending;
    private Runnable cancelAlarm;
    private long alarmGeneration;
    private volatile long backgroundAt, foregroundAt;
    private long recoveryStartNs, recoveryBackgroundMs;
    private volatile boolean foreground = true;

    SessionRetrySchedule(ReconnectBudget budget, SessionService.DelayScheduler delays, LongSupplier clock,
                         Lifecycle lifecycle, Runnable retry) {
        this.budget = budget;
        this.delays = delays;
        this.clock = clock;
        this.lifecycle = lifecycle;
        this.retry = retry;
    }

    Plan prepare(DiagnosticContext context, long now, long delayNs, boolean manual) {
        cancel();
        pending = new Plan(context, now + delayNs, manual);
        lifecycle.log("RETRY_PLAN", context, "delayMs=" + TimeUnit.NANOSECONDS.toMillis(delayNs)
                + " attempt=" + (budget.attempts() + 1) + " manual=" + manual);
        if (held()) park(now);
        return pending;
    }

    void schedule(Plan plan) {
        if (plan != pending || held()) return;
        cancelTimer();
        long ticket = alarmGeneration;
        long delay = millisUntil(plan.dueNs());
        long scheduledAt = clock.getAsLong() + TimeUnit.MILLISECONDS.toNanos(delay);
        Runnable cancellation = delays.schedule(delay, () -> {
            if (ticket != alarmGeneration) return;
            lifecycle.log("RETRY_DISPATCH", plan.context(), "schedulerLateMs=" + millisSince(scheduledAt)
                    + " planLateMs=" + millisSince(plan.dueNs()));
            retry.run();
        });
        if (ticket == alarmGeneration) cancelAlarm = cancellation;
        else cancellation.run();
    }

    void foreground(boolean visible, DiagnosticContext context) {
        foreground(visible, context, SessionService.State.IDLE, null);
    }

    void foreground(boolean visible, DiagnosticContext context, SessionService.State state, BooleanSupplier probe) {
        if (foreground == visible) return;
        foreground = visible;
        long now = clock.getAsLong();
        if (!visible) {
            backgroundAt = now;
            recoveryStartNs = 0;
            lifecycle.log("APP_BACKGROUNDED", context, "");
            if (held()) park(now);
            return;
        }
        long bgMs = millisSince(backgroundAt);
        foregroundAt = now;
        lifecycle.log("APP_FOREGROUNDED", context, "backgroundMs=" + bgMs);
        budget.resume(now);
        if (pending != null) {
            // Returning to foreground after a parked background drop recovers immediately
            // without waiting out leftover backoff, while still spending the bounded budget.
            if (!pending.manual() && pending.dueNs() > now) {
                pending = new Plan(pending.context(), now, false);
            }
            markForegroundRecovery(now, bgMs);
            lifecycle.log("RETRY_RESUMED", pending.context(), "delayMs=" + millisUntil(pending.dueNs()));
            schedule(pending);
            return;
        }
        resumeActiveConnection(context, state, probe, now, bgMs);
    }

    private void resumeActiveConnection(DiagnosticContext context, SessionService.State state,
                                        BooleanSupplier probe, long now, long bgMs) {
        if (state == SessionService.State.RECONNECT_WAIT
                || state == SessionService.State.RECONNECTING
                || state == SessionService.State.CONNECTING) {
            markForegroundRecovery(now, bgMs);
        } else if (state == SessionService.State.CONNECTED && probe != null && bgMs >= FOREGROUND_PROBE_MS) {
            boolean sent = probe.getAsBoolean();
            lifecycle.log("FOREGROUND_PROBE", context, "backgroundMs=" + bgMs + " sent=" + sent);
        }
    }

    void noteAutomaticReconnect(DiagnosticContext context) {
        long fgAge = foregroundAgeMs();
        if (fgAge >= 0 && fgAge <= FOREGROUND_RECOVERY_WINDOW_MS) {
            markForegroundRecovery(clock.getAsLong(), fgAge);
        }
        lifecycle.log("RECONNECT", context, "trigger=AUTOMATIC " + foregroundFields());
    }

    long backgroundAgeMs() {
        return foreground || backgroundAt == 0 ? -1 : millisSince(backgroundAt);
    }

    long foregroundAgeMs() {
        return !foreground || foregroundAt == 0 ? -1 : millisSince(foregroundAt);
    }

    String foregroundFields() {
        return "foreground=" + foreground + " bgAgeMs=" + backgroundAgeMs();
    }

    private void markForegroundRecovery(long now, long backgroundMs) {
        if (recoveryStartNs == 0) {
            recoveryStartNs = now;
            recoveryBackgroundMs = Math.max(0, backgroundMs);
        }
    }

    void completeForegroundRecovery(DiagnosticContext context, long now, long generation, long sequence) {
        if (recoveryStartNs == 0) return;
        long recoveryMs = TimeUnit.NANOSECONDS.toMillis(Math.max(0, now - recoveryStartNs));
        long bgMs = recoveryBackgroundMs;
        recoveryStartNs = 0;
        lifecycle.log("FOREGROUND_RECOVERED", context, "recoveryMs=" + recoveryMs
                + " backgroundMs=" + bgMs + " attempts=" + budget.attempts()
                + " generation=" + generation + " sequence=" + sequence);
    }

    void resetAll() {
        recoveryStartNs = 0;
        cancel();
    }

    int secondsRemaining() {
        if (pending == null || held()) return 0;
        return (int) ((millisUntil(pending.dueNs()) + 999) / 1000);
    }

    void cancel() {
        cancelTimer();
        pending = null;
        budget.resume(clock.getAsLong());
    }

    private void park(long now) {
        cancelTimer();
        budget.pause(now);
        lifecycle.log("RETRY_PARKED", pending.context(), "dueInMs=" + millisUntil(pending.dueNs()));
    }

    private boolean held() { return pending != null && !pending.manual() && !foreground; }

    private long millisUntil(long due) {
        return Math.max(0, (due - clock.getAsLong() + 999_999L) / 1_000_000L);
    }

    private long millisSince(long started) {
        return TimeUnit.NANOSECONDS.toMillis(Math.max(0, clock.getAsLong() - started));
    }

    private void cancelTimer() {
        alarmGeneration++;
        if (cancelAlarm != null) cancelAlarm.run();
        cancelAlarm = null;
    }
}
