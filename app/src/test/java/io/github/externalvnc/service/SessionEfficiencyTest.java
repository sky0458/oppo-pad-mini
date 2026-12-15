package io.github.externalvnc.service;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import io.github.externalvnc.common.EfficiencyStatus;
import io.github.externalvnc.common.EfficiencyStatus.Mode;
import io.github.externalvnc.common.EfficiencyStatus.Thermal;
import java.util.ArrayList;
import java.util.List;
import org.junit.Test;

public class SessionEfficiencyTest {
    @Test public void defaultAndUnsupportedNeverLowerOriginalOrConfiguredQuality() {
        Fixture f = new Fixture();
        f.policy.update(Thermal.SEVERE, false);
        assertEquals(Mode.MONITOR_ONLY, f.policy.status().mode());
        assertEquals(90, f.policy.clamp(90));
        f.policy.update(Thermal.UNKNOWN, true);
        assertEquals(Mode.UNAVAILABLE, f.policy.status().mode());
        assertEquals(60, f.policy.clamp(60));
        assertTrue(f.alarms.isEmpty());
    }

    @Test public void severeOptInLowersOnlyLocalCeilingAndRequiresContinuousCooldown() {
        Fixture f = new Fixture();
        f.policy.update(Thermal.SEVERE, true);
        assertEquals(Mode.HOT, f.policy.status().mode());
        assertEquals(30, f.policy.clamp(60));
        assertEquals(10, f.policy.clamp(10));
        f.policy.update(Thermal.LIGHT, true);
        f.policy.update(Thermal.NORMAL, true);
        assertEquals(1, f.alarms.size());
        assertEquals(Mode.COOLING, f.policy.status().mode());
        assertEquals(SessionEfficiency.COOLDOWN_MS, f.alarms.get(0).delay);
        f.policy.update(Thermal.MODERATE, true);
        assertTrue(f.alarms.get(0).cancelled);
        f.alarms.get(0).wake.run();
        assertEquals(Mode.HOT, f.policy.status().mode());
        assertEquals(30, f.policy.clamp(60));
        f.policy.update(Thermal.NORMAL, true);
        f.alarms.get(1).wake.run();
        assertEquals(Mode.READY, f.policy.status().mode());
        assertEquals(60, f.policy.clamp(60));
    }

    @Test public void optingOutRestoresCurrentConfiguredCapAndInvalidatesQueuedCallback() {
        Fixture f = new Fixture();
        f.policy.update(Thermal.SEVERE, true);
        f.policy.update(Thermal.NORMAL, true);
        f.policy.update(Thermal.NORMAL, false);
        assertTrue(f.alarms.get(0).cancelled);
        f.alarms.get(0).wake.run();
        assertEquals(Mode.MONITOR_ONLY, f.policy.status().mode());
        assertEquals(90, f.policy.clamp(90));
        assertEquals(3, f.events.size());
    }

    @Test public void observerCadenceSlowsOnlyQualifiedQuietOrHiddenSessions() {
        long now = 20_000_000_000L, earlier = 1_000_000_000L;
        assertEquals(1_000, SessionEfficiency.observerInterval(false, false, now, earlier));
        assertEquals(1_000, SessionEfficiency.observerInterval(true, true, now, 0));
        assertEquals(1_000, SessionEfficiency.observerInterval(true, true, now, now - 1));
        assertEquals(2_000, SessionEfficiency.observerInterval(true, true, now, earlier));
        assertEquals(5_000, SessionEfficiency.observerInterval(true, false, now, now - 1));
    }

    private static final class Alarm {
        final long delay;
        final Runnable wake;
        boolean cancelled;

        Alarm(long delay, Runnable wake) {
            this.delay = delay;
            this.wake = wake;
        }
    }

    private static final class Fixture {
        final List<EfficiencyStatus> events = new ArrayList<>();
        final List<Alarm> alarms = new ArrayList<>();
        final SessionEfficiency policy = new SessionEfficiency((millis, wake) -> {
            var alarm = new Alarm(millis, wake);
            alarms.add(alarm);
            return () -> alarm.cancelled = true;
        }, events::add);
    }
}
