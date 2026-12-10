package io.github.externalvnc.repo.manager.rfb;

import org.junit.Test;
import static org.junit.Assert.assertEquals;

public class NativeLatencySamplesTest {
    @Test public void missingAndBoundedNearestRank() {
        var samples = new NativeLatencySamples();
        samples.record(-1);
        assertEquals("0/-1/-1/-1", samples.summary());
        samples.record(1);
        assertEquals("1/1/1/1", samples.summary());
        for (int i = 1; i <= 300; i++) samples.record(i * 1_000L);
        assertEquals("256/172/288/298", samples.summary());
    }
}
