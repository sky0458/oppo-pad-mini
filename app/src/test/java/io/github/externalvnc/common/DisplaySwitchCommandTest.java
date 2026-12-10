package io.github.externalvnc.common;

import static org.junit.Assert.*;

import java.util.concurrent.TimeUnit;
import org.junit.Test;

public class DisplaySwitchCommandTest {
    private static final OperationIdentity ID = OperationIdentity.of(1, 2, 3, 4, 5, 6,
            OperationIdentity.OperationType.DISPLAY_SCOPE_SWITCH);

    @Test public void staleOrExpiredClaimsCannotReachTheWire() {
        assertRejected(new OperationIdentity.SessionIdentity(1, 1), 3, 5, 1);
        assertRejected(ID.session(), 4, 5, 1);
        assertRejected(ID.session(), 3, 6, 1);
        assertRejected(ID.session(), 3, 5, ns(DisplaySwitchCommand.QUEUE_TIMEOUT_MS));
        var cancelled = new DisplaySwitchCommand(ID, 101L, 0);
        assertTrue(cancelled.cancelQueued());
        assertFalse(cancelled.cancelQueued());
        assertFalse(cancelled.claim(ID.session(), 3, 5, 1));
        assertFalse(cancelled.flushed(1));
    }

    @Test public void claimedWritesCannotBeCancelledOrClaimedAgain() {
        var claimed = new DisplaySwitchCommand(ID, null, 0);
        assertTrue(claimed.claim(ID.session(), 3, 5, 1));
        assertFalse(claimed.cancelQueued());
        assertFalse(claimed.claim(ID.session(), 3, 5, 1));
        assertTrue(claimed.flushed(ns(50)));
        assertEquals(DisplaySwitchCommand.Phase.SENT, claimed.wire().phase());
        assertFalse(claimed.sendUncertain());
        assertFalse(claimed.flushed(ns(51)));
    }

    @Test public void aLateFlushCannotClearAnUncertainSend() {
        var timedOut = new DisplaySwitchCommand(ID, 101L, 0);
        assertTrue(timedOut.claim(ID.session(), 3, 5, ns(10)));
        assertFalse(timedOut.flushed(ns(10 + DisplaySwitchCommand.SEND_TIMEOUT_MS)));
        assertEquals(DisplaySwitchCommand.Phase.SEND_UNCERTAIN, timedOut.wire().phase());
        assertFalse(timedOut.flushed(ns(6_000)));
    }

    private static void assertRejected(OperationIdentity.SessionIdentity session, long generation,
                                       long output, long now) {
        var command = new DisplaySwitchCommand(ID, 101L, 0);
        assertFalse(command.claim(session, generation, output, now));
        assertEquals(DisplaySwitchCommand.Phase.CANCELLED, command.wire().phase());
    }

    private static long ns(long millis) { return TimeUnit.MILLISECONDS.toNanos(millis); }
}
