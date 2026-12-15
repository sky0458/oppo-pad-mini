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
    private record Recovery(long start, long backgroundMs, long session, long epoch, boolean reconnect) { }
    private volatile Recovery recovery;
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
            clearRecovery();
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
            markForegroundRecovery(context, now, bgMs, true, pending.context().epoch() + 1);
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
            markForegroundRecovery(context, now, bgMs, true,
                    context.epoch() + (state == SessionService.State.RECONNECT_WAIT ? 1 : 0));
        } else if (state == SessionService.State.CONNECTED) {
            markForegroundRecovery(context, now, bgMs, false, context.epoch());
        }
        if (state == SessionService.State.CONNECTED && probe != null && bgMs >= FOREGROUND_PROBE_MS) {
            boolean sent = probe.getAsBoolean();
            lifecycle.log("FOREGROUND_PROBE", context, "backgroundMs=" + bgMs + " sent=" + sent);
        }
    }

    void noteAutomaticReconnect(DiagnosticContext context) {
        upgradeRecovery(context);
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

    private synchronized void markForegroundRecovery(DiagnosticContext context, long now, long backgroundMs,
                                                     boolean reconnect, long epoch) {
        if (context.sessionId() > 0) recovery = new Recovery(now, backgroundMs, context.sessionId(), epoch, reconnect);
    }

    private synchronized void upgradeRecovery(DiagnosticContext context) {
        Recovery active = recovery;
        if (foreground && active != null && active.session() == context.sessionId()) {
            recovery = new Recovery(active.start(), active.backgroundMs(), active.session(),
                    Math.max(active.epoch(), context.epoch() + 1), true);
        }
    }

    private synchronized void clearRecovery() { recovery = null; }

    boolean awaitingOutputProof() { return recovery != null; }

    /** Only a draw/post proof scoped by the caller to the current visible output may complete this sample. */
    void recordCurrentOutputProof(DiagnosticContext context, long now, long outputRevision, long sequence) {
        Recovery completed = takeRecovery(context, now, outputRevision, sequence);
        if (completed == null) return;
        long elapsed = now - completed.start();
        long targetMs = completed.reconnect() ? 3_000L : 1_000L;
        String event = elapsed > TimeUnit.MILLISECONDS.toNanos(FOREGROUND_RECOVERY_WINDOW_MS)
                ? "FOREGROUND_RECOVERY_EXPIRED" : "FOREGROUND_RECOVERED";
        lifecycle.log(event, context, "recoveryMs=" + TimeUnit.NANOSECONDS.toMillis(elapsed)
                + " backgroundMs=" + completed.backgroundMs()
                + " mode=" + (completed.reconnect() ? "RECONNECT" : "ORDINARY")
                + " targetMs=" + targetMs + " withinTarget=" + (elapsed <= TimeUnit.MILLISECONDS.toNanos(targetMs))
                + " generation=" + context.frameGeneration() + " sequence=" + sequence
                + " outputRevision=" + outputRevision + " evidence=APPLICATION_OUTPUT_PROOF");
    }

    private synchronized Recovery takeRecovery(DiagnosticContext context, long now, long outputRevision, long sequence) {
        Recovery active = recovery;
        if (!foreground || active == null || active.session() != context.sessionId()) return null;
        if (outputRevision <= 0 || sequence <= 0 || context.frameGeneration() <= 0 || now <= active.start()) return null;
        if (active.reconnect() ? context.epoch() < active.epoch() : context.epoch() != active.epoch()) return null;
        recovery = null;
        return active;
    }

    long observerInterval(SessionService.State state, SessionTransportEvents events, FrameSyncCoordinator sync) {
        return SessionEfficiency.observerInterval(
                state == SessionService.State.CONNECTED && sync.sync() == io.github.externalvnc.common.FrameSyncState.SYNCED,
                foreground, clock.getAsLong(), events == null ? 0 : events.pipeline.lastActualPixelChangeNs());
    }

    boolean exhausted(long now, SessionService.State state, SessionTransportEvents events, FrameSyncCoordinator sync) {
        boolean waitingNetwork = state == SessionService.State.RECONNECTING || state == SessionService.State.RECONNECT_WAIT;
        boolean waitingSeed = state == SessionService.State.CONNECTED && events != null && !events.validatedFrame;
        if (budget.expired(now) && (waitingNetwork || (waitingSeed && !events.readingWithProgress()))) return true;
        if (budget.running() && sync.sync() == io.github.externalvnc.common.FrameSyncState.SYNCED
                && now - sync.synchronizedAt() >= TimeUnit.SECONDS.toNanos(60)) budget.reset();
        return false;
    }

    void resetAll() {
        clearRecovery();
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
