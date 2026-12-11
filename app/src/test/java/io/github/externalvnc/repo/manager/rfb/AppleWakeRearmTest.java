package io.github.externalvnc.repo.manager.rfb;

import java.util.concurrent.TimeUnit;
import org.junit.Test;
import static org.junit.Assert.*;

public class AppleWakeRearmTest {
    private static final long S = TimeUnit.SECONDS.toNanos(1);

    @Test public void startupKeyRearmsOnceAndLongIdleCanRearmAgain() {
        var wake = new AppleWakeRearm();
        assertFalse(wake.shouldRearm(3*S, 2*S, S, 2, false));
        assertTrue(wake.shouldRearm(3*S, 2*S, S, 2, true));
        assertFalse(wake.shouldRearm(4*S, 2*S, S, 2, true));
        assertFalse(wake.shouldRearm(34*S, 33*S, S, 2, true));
        assertTrue(wake.shouldRearm(100*S, 60*S, S, 2, false));
        assertFalse(wake.shouldRearm(101*S, 60*S, S, 2, true));
    }

    @Test public void normalTrafficMissingSeedAndInvalidClockNeverRearm() {
        var wake = new AppleWakeRearm();
        assertFalse(wake.shouldRearm(100*S, 100*S, S, 2, true));
        assertFalse(wake.shouldRearm(100*S, S, 0, 2, true));
        assertFalse(wake.shouldRearm(100*S, 101*S, S, 2, true));
    }
}
