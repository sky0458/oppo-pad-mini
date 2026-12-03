package io.github.externalvnc.service;

import io.github.externalvnc.common.LogLevel;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;
import org.junit.Test;
import static org.junit.Assert.*;

/** Deterministic unit tests for FR-14 lightweight main-thread heartbeat. */
public class MainThreadHeartbeatTest {
    private static final long SEC = TimeUnit.SECONDS.toNanos(1);

    @Test public void detectsStalledUiWithRateLimitAndSuppressesWhenBackgrounded() {
        ArrayDeque<Runnable> uiQueue = new ArrayDeque<>();
        List<String> logs = new ArrayList<>();
        MainThreadHeartbeat hb = new MainThreadHeartbeat(uiQueue::add,
                (level, category, msg) -> logs.add(level + ":" + category + ":" + msg));

        // Healthy foreground ping & immediate UI ack.
        hb.poll(1 * SEC, true);
        assertEquals(1, uiQueue.size());
        assertTrue(hb.hasPendingPing());
        uiQueue.remove().run();
        assertFalse(hb.hasPendingPing());
        assertEquals(0, hb.unresponsiveReports());

        // UI stalls: keeps at most one in-flight ping; warns after 5s and rate-limits for 30s.
        hb.poll(10 * SEC, true);
        assertEquals(1, uiQueue.size());
        hb.poll(13 * SEC, true);
        assertEquals(1, uiQueue.size()); // Still only 1 in-flight ping.
        assertEquals(0, hb.unresponsiveReports());

        hb.poll(15 * SEC, true);
        assertEquals(1, hb.unresponsiveReports());
        assertEquals(1, logs.size());
        assertTrue(logs.get(0).contains("WARN:RENDER:MainThreadHeartbeat unresponsive ageMs=5000"));

        // Rate-limited within 30s cooldown.
        hb.poll(25 * SEC, true);
        assertEquals(1, hb.unresponsiveReports());

        // After 30s cooldown, logs one more report.
        hb.poll(46 * SEC, true);
        assertEquals(2, hb.unresponsiveReports());

        // Going to background resets pending ping and never false-positives.
        hb.poll(47 * SEC, false);
        assertFalse(hb.hasPendingPing());
        hb.poll(100 * SEC, false);
        assertEquals(2, hb.unresponsiveReports());

        // Returning to foreground resumes normal ping/ack.
        uiQueue.clear();
        hb.poll(101 * SEC, true);
        assertEquals(1, uiQueue.size());
        uiQueue.remove().run();
        assertFalse(hb.hasPendingPing());
    }
}
