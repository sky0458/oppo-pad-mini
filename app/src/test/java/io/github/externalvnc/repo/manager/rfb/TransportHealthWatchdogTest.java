package io.github.externalvnc.repo.manager.rfb;

import org.junit.Test;
import static org.junit.Assert.*;
import static io.github.externalvnc.common.ConnectionHealth.*;

public class TransportHealthWatchdogTest {
    private static final long SECOND = 1_000_000_000L;

    private static TransportHealthWatchdog.Progress data(long read, long reading, long writing,
                                                         long message, long input, long waiting) {
        return new TransportHealthWatchdog.Progress(read * SECOND, read * SECOND, reading * SECOND,
                writing * SECOND, message * SECOND, input * SECOND, waiting * SECOND);
    }

    @Test public void normalIdleNeverProbesForThirtyMinutes() {
        var health = new TransportHealthWatchdog();
        for (int time = 6; time <= 1801; time++) {
            var check = health.check(time * SECOND, data(1, 2, 0, 0, 0, 0));
            assertEquals(IDLE, check.health());
            assertFalse(check.requestProbe());
        }
    }

    @Test public void meaningfulInputRequiresEvidenceBasedProbeAndTimesOutFromWrite() {
        var health = new TransportHealthWatchdog();
        var quiet = data(1, 2, 0, 0, 3, 0);
        assertFalse(health.check(7 * SECOND, quiet).requestProbe());
        assertTrue(health.check(8 * SECOND, quiet).requestProbe());
        assertEquals(SUSPECTED, health.check(29 * SECOND, quiet).health());
        health.flushedProbe(30 * SECOND, SECOND);
        assertEquals(PROBING, health.check(44 * SECOND, quiet).health());
        assertEquals(STALLED, health.check(45 * SECOND, quiet).health());
    }

    @Test public void partialMessageContinuingBytesLocalDecodeAndBlockedWriteAreDistinct() {
        var health = new TransportHealthWatchdog();
        health.flushedProbe(3 * SECOND, SECOND);
        assertEquals(SLOW, health.check(70 * SECOND, data(69, 69, 0, 4, 0, 1)).health());
        assertEquals(SLOW, health.check(90 * SECOND, data(69, 0, 0, 4, 0, 1)).health());
        assertEquals(STALLED, health.check(90 * SECOND, data(69, 70, 0, 4, 0, 1)).health());
        assertEquals(STALLED, health.check(90 * SECOND, data(89, 0, 75, 0, 0, 0)).health());
    }

    @Test public void protocolProgressClearsSuspicionWhileIncompleteSeedAllowsLaterRetry() {
        var health = new TransportHealthWatchdog();
        health.flushedProbe(2 * SECOND, SECOND);
        assertFalse(health.check(17 * SECOND, data(3, 4, 0, 0, 0, 1)).requestProbe());
        assertTrue(health.check(32 * SECOND, data(3, 4, 0, 0, 0, 1)).requestProbe());
    }
}
