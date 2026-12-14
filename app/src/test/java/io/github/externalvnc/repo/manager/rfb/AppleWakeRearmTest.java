package io.github.externalvnc.repo.manager.rfb;

import java.util.concurrent.TimeUnit;
import org.junit.Test;
import static org.junit.Assert.*;

public class AppleWakeRearmTest {
    private static final long S = TimeUnit.SECONDS.toNanos(1);

    @Test public void startupKeyRearmsOnceAndLongIdleCanRearmAgain() {
        var wake = new AppleWakeRearm();
        assertFalse(wake.shouldRearm(3*S, 2*S, S, 2, false, 2*S));
        assertTrue(wake.shouldRearm(3*S, 2*S, S, 2, true, 2*S));
        assertFalse(wake.shouldRearm(4*S, 2*S, S, 2, true, 2*S));
        assertFalse(wake.shouldRearm(34*S, 33*S, S, 2, true, 33*S));
        assertTrue(wake.shouldRearm(100*S, 60*S, S, 2, false, 60*S));
        assertFalse(wake.shouldRearm(101*S, 60*S, S, 2, true, 60*S));
    }

    @Test public void loginSubmitGetsOneBoundedRearmEvenAfterEarlierQuietKey() {
        var wake = new AppleWakeRearm();
        assertTrue(wake.shouldRearm(3*S, 2*S, S, 2, true, 2*S));
        assertTrue(wake.shouldRearmAfterLoginSubmit(4*S, S, 2));
        assertFalse(wake.shouldRearmAfterLoginSubmit(5*S, S, 2));
        assertFalse(wake.shouldRearmAfterLoginSubmit(100*S, S, 3));
        assertTrue(wake.shouldRearmAfterLoginSubmit(101*S, 100*S, 3));
        assertFalse(wake.shouldRearmAfterLoginSubmit(102*S, 100*S, 3));
    }

    @Test public void stateOnlyTrafficCannotMaskLongIdleAndNewGeometryRestartsTheWindow() {
        var wake = new AppleWakeRearm();
        assertFalse(wake.shouldRearm(40*S, 40*S, 35*S, 3, false, S));
        assertFalse(wake.shouldRearm(70*S, 70*S, 35*S, 3, false, 68*S));
        assertTrue(wake.shouldRearm(100*S, 100*S, 35*S, 3, false, 68*S));
        assertFalse(wake.shouldRearm(115*S, 115*S, 35*S, 3, false, 68*S));
    }

    @Test public void normalTrafficMissingSeedAndInvalidClockNeverRearm() {
        var wake = new AppleWakeRearm();
        assertFalse(wake.shouldRearm(100*S, 100*S, S, 2, true, 100*S));
        assertFalse(wake.shouldRearm(100*S, S, 0, 2, true, S));
        assertFalse(wake.shouldRearm(100*S, 101*S, S, 2, true, 101*S));
    }
}
