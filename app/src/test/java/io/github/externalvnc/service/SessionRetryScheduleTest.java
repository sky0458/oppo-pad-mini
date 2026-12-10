package io.github.externalvnc.service;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import io.github.externalvnc.common.DiagnosticContext;
import io.github.externalvnc.domain.ReconnectBudget;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.Test;

public class SessionRetryScheduleTest {
    private static final long SECOND = 1_000_000_000L;
    private static final DiagnosticContext CONTEXT = new DiagnosticContext(1, 2, 3);

    @Test public void cancelledAlarmCannotConsumeTheRearmedRetry() {
        var clock = new AtomicLong(1);
        var budget = new ReconnectBudget(() -> .5);
        budget.begin(clock.get());
        var calls = new AtomicInteger();
        var alarms = new ArrayList<Runnable>();
        var lifecycle = new ArrayList<String>();
        var schedule = new SessionRetrySchedule(budget, (delay, run) -> {
            alarms.add(run);
            return () -> { }; // A callback may already have been posted when cancelled.
        }, clock::get, (event, context, detail) -> lifecycle.add(event), calls::incrementAndGet);
        assertEquals(0, schedule.secondsRemaining());
        var plan = schedule.prepare(CONTEXT, clock.get(), SECOND, false);
        schedule.schedule(plan);
        assertEquals(1, schedule.secondsRemaining());
        schedule.foreground(false, CONTEXT);
        assertEquals(0, schedule.secondsRemaining());
        schedule.schedule(plan);
        clock.addAndGet(300 * SECOND);
        alarms.get(0).run();
        assertEquals(0, calls.get());
        assertTrue(budget.canAttempt(clock.get()));
        schedule.foreground(true, CONTEXT);
        alarms.get(0).run();
        assertEquals(0, calls.get());
        alarms.get(1).run();
        assertEquals(1, calls.get());
        schedule.cancel();
        schedule.schedule(plan);
        assertEquals(2, alarms.size());
        assertEquals(List.of("RETRY_PLAN", "APP_BACKGROUNDED", "RETRY_PARKED", "APP_FOREGROUNDED",
                "RETRY_RESUMED", "RETRY_DISPATCH"), lifecycle);
    }

    @Test public void synchronousManualDispatchCanClearTheAlarmDuringRegistration() {
        var counter = new AtomicInteger();
        var scheduleRef = new AtomicReference<SessionRetrySchedule>();
        var budget = new ReconnectBudget(() -> .5);
        budget.begin(0);
        var schedule = new SessionRetrySchedule(budget, (delay, run) -> {
            assertEquals(0, delay);
            run.run();
            return counter::incrementAndGet;
        }, () -> 1, (event, context, detail) -> { }, () -> scheduleRef.get().cancel());
        scheduleRef.set(schedule);
        schedule.foreground(false, CONTEXT);
        var manual = schedule.prepare(CONTEXT, 1, 0, true);
        schedule.schedule(manual);
        schedule.foreground(true, CONTEXT);
        assertEquals(1, counter.get());
    }
}
