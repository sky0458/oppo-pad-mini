package io.github.externalvnc.service;

import io.github.externalvnc.common.DiagnosticContext;
import io.github.externalvnc.domain.ReconnectBudget;
import java.util.concurrent.TimeUnit;
import java.util.function.LongSupplier;

/** Owns the retry alarm on the UI dispatcher and parks automatic retries while the app is backgrounded. */
final class SessionRetrySchedule {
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
    private long alarmGeneration, backgroundAt;
    private boolean foreground = true;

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
        if (foreground == visible) return;
        foreground = visible;
        long now = clock.getAsLong();
        if (!visible) {
            backgroundAt = now;
            lifecycle.log("APP_BACKGROUNDED", context, "");
            if (held()) park(now);
            return;
        }
        lifecycle.log("APP_FOREGROUNDED", context, "backgroundMs=" + millisSince(backgroundAt));
        budget.resume(now);
        if (pending != null) {
            lifecycle.log("RETRY_RESUMED", pending.context(), "delayMs=" + millisUntil(pending.dueNs()));
            schedule(pending);
        }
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
