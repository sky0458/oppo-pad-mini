package io.github.externalvnc.repo.manager.rfb.codec;

import java.util.concurrent.atomic.AtomicLong;
import org.junit.Test;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.assertEquals;

public class NativeReaderTimingTest {
    @Test public void distinguishesCpuAndWallAndSampledPacketWork() {
        var wall = new AtomicLong(100);
        var cpu = new AtomicLong(20);
        var timing = new NativeReaderTiming(wall::get,cpu::get);
        timing.startRead();wall.addAndGet(800);cpu.addAndGet(50);timing.endRead();
        timing.startDecode();wall.addAndGet(400);cpu.addAndGet(300);timing.endDecode(1,100,5);
        timing.startBegin();wall.addAndGet(10);cpu.addAndGet(8);timing.endBegin();
        timing.startCommit();wall.addAndGet(50);cpu.addAndGet(30);timing.endCommit();
        String s=timing.summary();
        assertTrue(s.contains("readTiming=1/1/0/800/50/750/800"));
        assertTrue(s.contains("decodeTiming=1/1/0/400/300/100/400"));
        assertTrue(s.contains("beginTiming=1/1/0/10/8/2/10"));
        assertTrue(s.contains("commitTiming=1/1/0/50/30/20/50"));
        assertTrue(s.contains("partialMix=1/100/5"));
    }

    @Test public void completeRotatingPeriodSamplesBothAlternatingPacketKinds() {
        var wall = new AtomicLong();
        var cpu = new AtomicLong();
        var timing = new NativeReaderTiming(() -> wall.addAndGet(100), () -> cpu.addAndGet(10));
        for (int i=0;i<128*128;i++) {
            timing.startDecode();
            timing.endDecode(i&1,1,1);
        }
        String result=timing.summary();
        assertTrue(result.contains("decodeTiming=16384/128/0/"));
        assertTrue(result.contains("fullMix=64/64/64"));
        assertTrue(result.contains("partialMix=64/64/64"));
        var off = new NativeReaderTiming(() -> {throw new AssertionError("disabled wall");},
                () -> {throw new AssertionError("disabled CPU");}, false);
        off.startDecode();off.endDecode(0,1,1);
        assertTrue(off.summary().contains("decodeTiming=0/0/0/0/0/0/0"));
    }

    @Test public void boundedSampleCadenceAndUnavailableClockExplicit() {
        var calls = new AtomicLong();
        var timing = new NativeReaderTiming(() -> 100, () -> { calls.incrementAndGet(); return -1; });
        for (int i=0;i<1024;i++){timing.startDecode();timing.endDecode(0,1,1);}
        assertEquals(16,calls.get());
        assertTrue(timing.summary().contains("decodeTiming=1024/0/8/0/0/0/0"));
        assertTrue(timing.summary().contains("fullMix=0/0/0"));
        assertTrue(timing.summary().contains("sampleStride=128"));
    }
}
