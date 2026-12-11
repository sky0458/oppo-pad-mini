package io.github.externalvnc.service;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.Test;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

public class PresenterCpuSamplerTest {
    @Test public void sparseSamplesOnlyPositiveConsistentPostCalls() {
        var cpu = new AtomicLong(100);
        var reads = new AtomicLong();
        List<String> records = new ArrayList<>();
        var sampler = new PresenterCpuSampler(() -> {
            reads.incrementAndGet();
            return cpu.get();
        }, (message, generation) -> records.add(generation + ":" + message));
        long start = sampler.begin(10);
        cpu.set(103);
        long sampled = sampler.measure(start, 8, 4);
        assertTrue(records.isEmpty());
        sampler.publish(sampled, 18, 8, 7, 9);
        assertEquals(2, reads.get());
        assertEquals(-1, sampler.begin(2_000_000_009L));
        assertEquals(2, reads.get());
        assertEquals(1, records.size());
        assertTrue(records.get(0).startsWith("7:schemaVersion=1 sampledAtNs=18"));
        assertTrue(records.get(0).contains("sampledPostCpuNs=3 sampledPostWallNs=8 sampledPostOffCpuNs=5"));
        assertTrue(records.get(0).contains("lastPostOutputRevision=9"));
        start = sampler.begin(2_000_000_010L);
        sampler.publish(sampler.measure(start, 10, 0), 2_000_000_020L, 10, 7, 9);
        assertEquals(3, reads.get());
        start = sampler.begin(4_000_000_010L);
        cpu.set(200);
        sampler.publish(sampler.measure(start, 10, 4), 4_000_000_020L, 10, 7, 9);
        assertEquals(1, records.size());
    }

    @Test public void unavailableCpuAndBrokenDiagnosticSinkAreAdvisory() {
        var absent = new PresenterCpuSampler(() -> { throw new IllegalStateException(); }, (m, g) -> {
            throw new AssertionError("unexpected sample");
        });
        assertEquals(-1, absent.begin(1));
        absent.publish(absent.measure(-1, 1, 4), 2, 1, 1, 1);
        var broken = new PresenterCpuSampler(() -> 5, (m, g) -> { throw new IllegalStateException(); });
        broken.publish(broken.measure(broken.begin(1), 2, 4), 3, 2, 1, 1);
    }
}
