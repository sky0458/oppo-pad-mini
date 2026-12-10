package io.github.externalvnc.common;

import java.util.concurrent.atomic.AtomicLong;
import org.junit.Test;
import static org.junit.Assert.*;

public class InputDiagnosticsTest {
    @Test public void retainsNewInputAtBoundedCadenceAndDistinguishesMissingSamples() {
        AtomicLong now = new AtomicLong(1);
        var diagnostic = new InputDiagnostics(now::get);
        assertNull(diagnostic.retainedSummary());
        diagnostic.timing(InputDiagnostics.Stage.CURSOR_CALLBACK, 1_001_000_000L);
        assertNull(diagnostic.retainedSummary());
        diagnostic.captured(InputSource.values()[0], 0, 1_000_000);
        String first = diagnostic.retainedSummary();
        assertNotNull(first);
        assertTrue(first.contains("capturedSamples=1"));
        assertTrue(first.contains("WRITER_WAITSamples=0"));
        assertTrue(first.contains("CURSOR_CALLBACKOverflow=1"));
        diagnostic.captured(InputSource.values()[0], 0, 2_000_000);
        assertNull(diagnostic.retainedSummary());
        now.addAndGet(10_000_000_000L);
        assertNotNull(diagnostic.retainedSummary());
        assertNull(diagnostic.retainedSummary());
        diagnostic.captured(InputSource.values()[0], 0, 1);
        now.addAndGet(22_000_000_000L);
        assertNull(diagnostic.retainedSummary());
    }
}
