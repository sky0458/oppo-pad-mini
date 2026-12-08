package io.github.externalvnc.service;

import org.junit.Test;
import static org.junit.Assert.assertEquals;

public class NativePostRetryTest {
    @Test public void boundedBackoffAndOneExhaustionSignalResetOnSuccessAndOutputChange() {
        var retry = new NativePostRetry();
        assertEquals(50_000_000L, retry.rejected(1, 1));
        assertEquals(100_000_000L, retry.rejected(1, 1));
        assertEquals(200_000_000L, retry.rejected(1, 1));
        assertEquals(-1L, retry.rejected(1, 1));
        assertEquals(0L, retry.rejected(1, 1));
        retry.acknowledged(1, 1);
        assertEquals(50_000_000L, retry.rejected(1, 1));
        assertEquals(50_000_000L, retry.rejected(1, 2));
        assertEquals(50_000_000L, retry.rejected(2, 2));
        retry.acknowledged(3, 3);
        assertEquals(50_000_000L, retry.rejected(3, 3));
    }
}
