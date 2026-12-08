package io.github.externalvnc.repo.manager.rfb;

import io.github.externalvnc.repo.manager.rfb.codec.DecodeResult;
import io.github.externalvnc.repo.manager.rfb.codec.EncodingId;
import org.junit.Test;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.assertFalse;

public class NativeMvsTelemetryTest {
    @Test public void onlyMvsSuccessfulWireRectanglesContributeAndUnknownIsExplicit() {
        var stats = new NativeMvsTelemetry(7);
        stats.record(DecodeResult.stateUpdate(EncodingId.ARD_MVS, 40, 1_000, 5_000));
        stats.record(DecodeResult.stateUpdate(EncodingId.RAW, 100, 80_000, 90_000));
        String line = stats.format(false, 3, 100, true);
        assertTrue(line.contains("transportEpoch=7 frameGeneration=3"));
        assertTrue(line.contains("completedWireBytes=40"));
        assertTrue(line.contains("packetRead=1/1/1/1 jniDecode=1/5/5/5"));
        assertTrue(line.contains("statsAvailable=false"));
        assertTrue(line.contains("idctNs=unavailable"));
        assertFalse(line.contains("cacheRefs="));
    }
}
