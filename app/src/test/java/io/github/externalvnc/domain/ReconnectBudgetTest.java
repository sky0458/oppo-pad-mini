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

    @Test public void intentionalPausePreservesAttemptsAndRemainingActiveTime() {
        long second = 1_000_000_000L;
        ReconnectBudget budget = new ReconnectBudget(() -> .5);
        budget.pause(0);
        assertFalse(budget.canAttempt(second));
        budget.begin(0);
        budget.attempted();
        budget.pause(110 * second);
        budget.pause(220 * second);
        assertEquals(120 * second, budget.deadline());
        assertEquals(2 * second, budget.nextDelay(230 * second));
        budget.resume(250 * second);
        assertEquals(260 * second, budget.deadline());
        assertEquals(1, budget.attempts());
        assertTrue(budget.canAttempt(259 * second));
        assertTrue(budget.expired(260 * second));
        budget.reset();
        assertFalse(budget.running());
    }
}
