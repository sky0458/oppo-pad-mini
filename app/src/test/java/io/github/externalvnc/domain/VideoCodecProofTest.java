package io.github.externalvnc.domain;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

import io.github.externalvnc.repo.VideoProofDevice;
import java.util.ArrayList;
import java.util.List;
import java.util.function.BooleanSupplier;
import org.junit.Test;

/** Verifies the acceptance rules independently of the Android codec hardware. */
public class VideoCodecProofTest {
    private static final class Evidence implements VideoProofDevice {
        final List<String> calls = new ArrayList<>();
        boolean staleRejected = true;
        int wrongMarker, wrongTime, wrongSize;

        @Override public Segment decode(long generation, int first, int last, long retired, BooleanSupplier cancelled) {
            calls.add(generation + ":" + first + "-" + last + ":" + retired);
            var frames = new ArrayList<Frame>();
            for (int n = first; n <= last; n++)
                frames.add(new Frame((n - 1) * 125_000L + (n == wrongTime ? 1 : 0),
                        n == wrongSize ? 32 : 64, 64, n == wrongMarker ? 0 : n));
            return new Segment("sample.codec", generation, staleRejected, frames);
        }

        @Override public void close() { calls.add("close"); }
    }

    @Test public void checksBothSegmentsWithTheDependencyGapAndClosesOnce() throws Exception {
        var evidence = new Evidence();
        String result = new VideoCodecProof(() -> evidence).verify(() -> false);
        assertTrue(result.contains("original=1,2 recovery=5,6,7,8 skipped=3,4"));
        assertEquals(List.of("1:1-2:0", "2:5-8:1", "close"), evidence.calls);
    }

    @Test public void countsAloneDoNotPassWithWrongPixelsTimestampsOrSize() {
        for (int fault = 0; fault < 3; fault++) {
            var evidence = new Evidence();
            if (fault == 0) evidence.wrongMarker = 5;
            if (fault == 1) evidence.wrongTime = 5;
            if (fault == 2) evidence.wrongSize = 5;
            var error = assertThrows(VideoProofDevice.Failure.class,
                    () -> new VideoCodecProof(() -> evidence).verify(() -> false));
            assertEquals(VideoProofDevice.Fault.CONTENT, error.fault());
            assertEquals(List.of("1:1-2:0", "2:5-8:1", "close"), evidence.calls);
        }
    }

    @Test public void staleAcceptanceAndCancellationCannotProduceASuccessReport() {
        var evidence = new Evidence();
        evidence.staleRejected = false;
        var proof = new VideoCodecProof(() -> evidence);
        assertEquals(VideoProofDevice.Fault.GENERATION,
                assertThrows(VideoProofDevice.Failure.class, () -> proof.verify(() -> false)).fault());
        assertEquals(List.of("1:1-2:0", "2:5-8:1", "close"), evidence.calls);
        assertEquals(VideoProofDevice.Fault.CANCELLED,
                assertThrows(VideoProofDevice.Failure.class, () -> proof.verify(() -> true)).fault());
        assertEquals(3, evidence.calls.size());
    }
}
