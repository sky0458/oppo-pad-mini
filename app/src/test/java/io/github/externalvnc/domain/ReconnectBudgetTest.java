package io.github.externalvnc.domain;

import org.junit.Test;
import static org.junit.Assert.*;

public class ReconnectBudgetTest {
    @Test public void boundsJitterAttemptsElapsedTimeAndReset() {
        long second = 1_000_000_000L;
        ReconnectBudget low = new ReconnectBudget(() -> 0);
        ReconnectBudget high = new ReconnectBudget(() -> 1);
        low.begin(second);
        high.begin(second);
        for (int delay : new int[]{1, 2, 4, 8, 15, 30}) {
            assertEquals(delay * 800_000_000L, low.nextDelay(second));
            assertEquals(delay * 1_200_000_000L, high.nextDelay(second));
            low.attempted();
            high.attempted();
        }
        assertEquals(-1, high.nextDelay(second));
        low.reset();
        low.begin(10 * second);
        assertEquals(second / 2, low.nextDelay(130 * second - second / 2));
        low.begin(100 * second);
        assertFalse(low.canAttempt(130 * second));
    }
}
