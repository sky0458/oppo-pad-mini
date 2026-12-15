package io.github.externalvnc.service;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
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

    @Test public void backgroundDurationsParkWithoutStormAndRecoverImmediatelyOnForeground() {
        long[] backgroundSeconds = {4, 6, 10, 30};
        for (long bgSec : backgroundSeconds) {
            var clock = new AtomicLong(10 * SECOND);
            var budget = new ReconnectBudget(() -> .5);
            budget.begin(clock.get());
            var delays = new ArrayList<Long>();
            var alarms = new ArrayList<Runnable>();
            var events = new ArrayList<String>();
            var calls = new AtomicInteger();
            var schedule = new SessionRetrySchedule(budget, (delay, run) -> {
                delays.add(delay);
                alarms.add(run);
                return () -> { };
            }, clock::get, (event, context, detail) -> events.add(event + " " + detail), calls::incrementAndGet);

            assertEquals("foreground=true bgAgeMs=-1", schedule.foregroundFields());
            schedule.foreground(false, CONTEXT);
            clock.addAndGet(2 * SECOND);
            assertEquals("foreground=false bgAgeMs=2000", schedule.foregroundFields());
            // Drop occurs while backgrounded with 8s backoff still ahead when returning.
            var plan = schedule.prepare(CONTEXT, clock.get(), 8 * SECOND, false);
            schedule.schedule(plan);
            assertTrue("background drop must never arm a timer", alarms.isEmpty());
            clock.addAndGet((bgSec - 2) * SECOND);
            assertEquals(0, calls.get());

            schedule.foreground(true, CONTEXT);
            assertEquals(1, delays.size());
            assertEquals(0L, delays.get(0).longValue());
            alarms.get(0).run();
            assertEquals(1, calls.get());
            clock.addAndGet(150_000_000L);
            schedule.recordCurrentOutputProof(new DiagnosticContext(1, 3, 3), clock.get(), 5, 12);
            schedule.recordCurrentOutputProof(new DiagnosticContext(1, 3, 3), clock.get(), 5, 13);
            assertEquals(1, events.stream().filter(e -> e.startsWith("FOREGROUND_RECOVERED ")).count());
            assertTrue(events.stream().anyMatch(e -> e.contains("FOREGROUND_RECOVERED recoveryMs=150 backgroundMs="
                    + (bgSec * 1000))));
        }
    }

    @Test public void ordinaryProofRequiresCurrentIdentityAndReportsBudgetMiss() {
        var clock = new AtomicLong(SECOND);
        var events = new ArrayList<String>();
        var schedule = new SessionRetrySchedule(new ReconnectBudget(() -> .5), (delay, run) -> () -> { },
                clock::get, (event, context, detail) -> events.add(event + " " + detail), () -> { });
        schedule.foreground(false, CONTEXT, SessionService.State.CONNECTED, null);
        schedule.foreground(true, CONTEXT, SessionService.State.CONNECTED, null);
        schedule.recordCurrentOutputProof(CONTEXT, clock.get(), 7, 1);
        clock.addAndGet(SECOND + 1);
        schedule.recordCurrentOutputProof(new DiagnosticContext(1, 1, 3), clock.get(), 7, 1);
        schedule.recordCurrentOutputProof(new DiagnosticContext(9, 2, 3), clock.get(), 7, 1);
        schedule.recordCurrentOutputProof(CONTEXT, clock.get(), 0, 1);
        assertEquals(0, events.stream().filter(e -> e.startsWith("FOREGROUND_RECOVERED ")).count());
        schedule.recordCurrentOutputProof(CONTEXT, clock.get(), 7, 1);
        schedule.recordCurrentOutputProof(CONTEXT, clock.get(), 7, 2);
        assertEquals(1, events.stream().filter(e -> e.startsWith("FOREGROUND_RECOVERED ")).count());
        assertTrue(events.stream().anyMatch(e -> e.contains("mode=ORDINARY targetMs=1000 withinTarget=false")));
    }

    @Test public void overdueProofReportsExpiredOnceWithoutArmingATimer() {
        var clock = new AtomicLong(SECOND);
        var events = new ArrayList<String>();
        var schedule = new SessionRetrySchedule(new ReconnectBudget(() -> .5), (delay, run) -> {
            throw new AssertionError("tracking must not schedule a timer");
        }, clock::get, (event, context, detail) -> events.add(event), () -> { });
        schedule.foreground(false, CONTEXT, SessionService.State.CONNECTED, null);
        schedule.foreground(true, CONTEXT, SessionService.State.CONNECTED, null);
        clock.addAndGet(16 * SECOND);
        schedule.recordCurrentOutputProof(CONTEXT, clock.get(), 7, 1);
        schedule.recordCurrentOutputProof(CONTEXT, clock.get(), 7, 2);
        assertEquals(List.of("APP_BACKGROUNDED", "APP_FOREGROUNDED", "FOREGROUND_RECOVERY_EXPIRED"), events);
    }

    @Test public void foregroundProbeAndReconnectWindowRespectThresholdsAndReset() {
        var clock = new AtomicLong(5 * SECOND);
        var budget = new ReconnectBudget(() -> .5);
        budget.begin(clock.get());
        var events = new ArrayList<String>();
        var probes = new AtomicInteger();
        var schedule = new SessionRetrySchedule(budget, (delay, run) -> () -> { },
                clock::get, (event, context, detail) -> events.add(event + " " + detail), () -> { });

        // Short 2s background (< 3s threshold): no foreground probe.
        schedule.foreground(false, CONTEXT, SessionService.State.CONNECTED, () -> {
            probes.incrementAndGet();
            return true;
        });
        clock.addAndGet(2 * SECOND);
        schedule.foreground(true, CONTEXT, SessionService.State.CONNECTED, () -> {
            probes.incrementAndGet();
            return true;
        });
        assertEquals(0, probes.get());

        // 6s background (>= 3s threshold): probes once when CONNECTED.
        schedule.foreground(false, CONTEXT, SessionService.State.CONNECTED, null);
        clock.addAndGet(6 * SECOND);
        schedule.foreground(true, CONTEXT, SessionService.State.CONNECTED, () -> {
            probes.incrementAndGet();
            return true;
        });
        assertEquals(1, probes.get());
        assertTrue(events.stream().anyMatch(e -> e.startsWith("FOREGROUND_PROBE backgroundMs=6000 sent=true")));

        // Automatic disconnect within 15s of foreground return arms recovery tracking.
        clock.addAndGet(2 * SECOND);
        schedule.noteAutomaticReconnect(CONTEXT);
        clock.addAndGet(100_000_000L);
        schedule.recordCurrentOutputProof(CONTEXT, clock.get(), 1, 2);
        assertEquals(0, events.stream().filter(e -> e.startsWith("FOREGROUND_RECOVERED ")).count());
        schedule.recordCurrentOutputProof(new DiagnosticContext(1, 3, 3), clock.get(), 1, 2);
        assertTrue(events.stream().anyMatch(e -> e.startsWith("FOREGROUND_RECOVERED recoveryMs=2100")));

        // Outside 15s window or while backgrounded, noteAutomaticReconnect does not arm stale recovery.
        clock.addAndGet(20 * SECOND);
        schedule.noteAutomaticReconnect(CONTEXT);
        schedule.recordCurrentOutputProof(new DiagnosticContext(1, 3, 3), clock.get(), 1, 3);
        assertEquals(1, events.stream().filter(e -> e.startsWith("FOREGROUND_RECOVERED ")).count());

        // Connecting / reconnecting / reconnect_wait foreground returns arm recovery, and resetAll clears it.
        for (SessionService.State state : new SessionService.State[]{
                SessionService.State.CONNECTING, SessionService.State.RECONNECTING, SessionService.State.RECONNECT_WAIT}) {
            schedule.foreground(false, CONTEXT, state, null);
            clock.addAndGet(4 * SECOND);
            schedule.foreground(true, CONTEXT, state, null);
            schedule.resetAll();
            schedule.recordCurrentOutputProof(new DiagnosticContext(1, 3, 3), clock.get(), 1, 4);
        }
        assertEquals(1, events.stream().filter(e -> e.startsWith("FOREGROUND_RECOVERED ")).count());

        // Null probe when connected does not throw or emit probe event.
        schedule.foreground(false, CONTEXT, SessionService.State.CONNECTED, null);
        clock.addAndGet(5 * SECOND);
        schedule.foreground(true, CONTEXT, SessionService.State.CONNECTED, null);
        assertEquals(1, events.stream().filter(e -> e.startsWith("FOREGROUND_PROBE ")).count());

        // Background automatic reconnect logs background fields without arming foreground recovery.
        schedule.foreground(false, CONTEXT, SessionService.State.CONNECTED, null);
        clock.addAndGet(5 * SECOND);
        schedule.noteAutomaticReconnect(CONTEXT);
        assertTrue(events.stream().anyMatch(e -> e.contains("RECONNECT trigger=AUTOMATIC foreground=false bgAgeMs=5000")));
    }
    @Test public void retryExhaustionDistinguishesNetworkWaitFromSeedMakingProgress() {
        var clock = new AtomicLong(SECOND);
        var budget = new ReconnectBudget(() -> .5);
        budget.begin(clock.get());
        var schedule = schedule(budget, clock);
        var sync = new FrameSyncCoordinator();
        var events = new Transport(clock);
        assertFalse(schedule.exhausted(clock.get(), SessionService.State.RECONNECT_WAIT, null, sync));
        clock.set(budget.deadline());
        assertTrue(schedule.exhausted(clock.get(), SessionService.State.RECONNECTING, null, sync));
        assertTrue(schedule.exhausted(clock.get(), SessionService.State.RECONNECT_WAIT, null, sync));
        assertFalse(schedule.exhausted(clock.get(), SessionService.State.CONNECTED, null, sync));
        assertTrue(schedule.exhausted(clock.get(), SessionService.State.CONNECTED, events, sync));
        events.reading = true;
        assertFalse(schedule.exhausted(clock.get(), SessionService.State.CONNECTED, events, sync));
        events.validatedFrame = true;
        events.reading = false;
        assertFalse(schedule.exhausted(clock.get(), SessionService.State.CONNECTED, events, sync));
    }

    @Test public void retryBudgetResetsOnlyAfterSixtySecondsOfSynchronizedOutput() {
        var clock = new AtomicLong(SECOND);
        var budget = new ReconnectBudget(() -> .5);
        var schedule = schedule(budget, clock);
        var sync = new FrameSyncCoordinator();
        budget.begin(clock.get());
        assertTrue(sync.onFrameApplied(3, 1, true, clock.get()));
        assertFalse(schedule.exhausted(61 * SECOND - 1, SessionService.State.CONNECTED, null, sync));
        assertTrue(budget.running());
        assertFalse(schedule.exhausted(61 * SECOND, SessionService.State.CONNECTED, null, sync));
        assertFalse(budget.running());
    }

    @Test public void observerSlowsOnlyWithTrustedSyncAndConfirmedInactivityOrBackground() {
        var clock = new AtomicLong(SECOND);
        var schedule = schedule(new ReconnectBudget(() -> .5), clock);
        var sync = new FrameSyncCoordinator();
        var events = new Transport(clock);
        events.pipeline.recordValidPixelDecoded(clock.get(), true, false);
        clock.addAndGet(25 * SECOND);
        assertEquals(1_000, schedule.observerInterval(SessionService.State.CONNECTED, events, sync));
        assertTrue(sync.onFrameApplied(3, 1, true, clock.get()));
        assertEquals(2_000, schedule.observerInterval(SessionService.State.CONNECTED, events, sync));
        assertEquals(1_000, schedule.observerInterval(SessionService.State.CONNECTED, null, sync));
        assertEquals(1_000, schedule.observerInterval(SessionService.State.RECONNECTING, events, sync));
        schedule.foreground(false, CONTEXT);
        assertEquals(5_000, schedule.observerInterval(SessionService.State.CONNECTED, events, sync));
        assertEquals(1_000, schedule.observerInterval(SessionService.State.RECONNECT_WAIT, events, sync));
    }

    @Test public void foregroundProofCannotOutliveBackgroundOrBorrowAnotherSessionReconnect() {
        var clock = new AtomicLong(SECOND);
        var schedule = schedule(new ReconnectBudget(() -> .5), clock);
        assertEquals(-1, schedule.foregroundAgeMs());
        schedule.foreground(false, CONTEXT);
        assertEquals(-1, schedule.foregroundAgeMs());
        schedule.foreground(true, DiagnosticContext.APP, SessionService.State.CONNECTED, null);
        assertFalse(schedule.awaitingOutputProof());
        schedule.foreground(false, CONTEXT);
        schedule.foreground(true, CONTEXT, SessionService.State.CONNECTED, null);
        assertTrue(schedule.awaitingOutputProof());
        clock.incrementAndGet();
        assertEquals(0, schedule.foregroundAgeMs());
        schedule.noteAutomaticReconnect(new DiagnosticContext(9, 2, 3));
        schedule.recordCurrentOutputProof(CONTEXT, clock.get(), 7, 0);
        schedule.recordCurrentOutputProof(new DiagnosticContext(1, 2, 0), clock.get(), 7, 1);
        assertTrue(schedule.awaitingOutputProof());
        schedule.recordCurrentOutputProof(CONTEXT, clock.get(), 7, 1);
        assertFalse(schedule.awaitingOutputProof());
        schedule.foreground(false, CONTEXT);
        schedule.recordCurrentOutputProof(CONTEXT, clock.get(), 7, 2);
        assertFalse(schedule.awaitingOutputProof());
    }

    private static SessionRetrySchedule schedule(ReconnectBudget budget, AtomicLong clock) {
        return new SessionRetrySchedule(budget, (delay, run) -> () -> { },
                clock::get, (event, context, detail) -> { }, () -> { });
    }

    private static final class Transport extends SessionTransportEvents {
        boolean reading;
        Transport(AtomicLong clock) {
            super(1, 2, Runnable::run, clock::get, null, null, null, null, null, null);
        }
        @Override boolean readingWithProgress() { return reading; }
        @Override public void onConnected(String name, int w, int h) { }
        @Override boolean isCurrent() { return true; }
        @Override FrameDeliveryCoordinator output() { return null; }
        @Override SessionPresentation presentation() { return null; }
        @Override boolean liveRecovery(io.github.externalvnc.common.OperationIdentity id) { return false; }
        @Override boolean acceptsFrame(SessionService.Frame frame) { return false; }
        @Override io.github.externalvnc.common.ResolutionEvidence resolutionEvidence() { return null; }
        @Override void transportChanged() { }
        @Override void transportHealth(io.github.externalvnc.common.ConnectionHealth health) { }
        @Override boolean refreshState(io.github.externalvnc.common.FrameRefreshState next) { return false; }
    }
}
