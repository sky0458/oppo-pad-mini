package io.github.externalvnc.app;

import io.github.externalvnc.common.DiagnosticContext;
import io.github.externalvnc.common.NativeProfilingControl;
import io.github.externalvnc.common.OperationIdentity;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.Test;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.assertThrows;

public class PerformanceCaptureTest {
    private static final DiagnosticContext SESSION = new DiagnosticContext(1, 1, 1);
    private static byte[] bytes(String value) { return value.getBytes(StandardCharsets.UTF_8); }

    @Test public void sceneMarkersAreBoundedOrderedAndScopedToOneCapture() throws Exception {
        var clock = new AtomicLong(100);
        var capture = new PerformanceCapture(clock::get);
        capture.start(7200, 1, "", Instant.EPOCH, 0);
        assertFalse(capture.markScene(2, CaptureScene.MIXED));
        assertTrue(capture.markScene(1, CaptureScene.WINDOWED_VIDEO));
        clock.addAndGet(100);
        assertTrue(capture.markScene(1, CaptureScene.FULLSCREEN_VIDEO));
        for (int i = 2; i < 64; i++) assertTrue(capture.markScene(1, CaptureScene.SCROLL));
        assertFalse(capture.markScene(1, CaptureScene.STATIC));
        String text = capture.export(true, 0);
        assertTrue(text.contains("Capture Scene: sampledAtNs=100 scene=WINDOWED_VIDEO\n"
                + "Capture Scene: sampledAtNs=200 scene=FULLSCREEN_VIDEO\n"));
        assertFalse(capture.markScene(1, CaptureScene.MIXED));
        capture.start(30, 1, "", Instant.EPOCH, 0);
        clock.addAndGet(30_000_000_000L);
        assertFalse(capture.markScene(1, CaptureScene.STATIC));
        assertFalse(capture.export(true, 0).contains("Capture Scene:"));
    }

    @Test public void scopedCaptureExpiresWithoutTimerAndDoesNotRetainOtherCategories() throws Exception {
        var clock = new AtomicLong(1);
        var capture = new PerformanceCapture(clock::get);
        assertEquals("state=EMPTY", capture.status(false, 0));
        assertThrows(IOException.class, () -> capture.export(false, 0));
        capture.start(30, 1, "abi=arm64-v8a", Instant.EPOCH, 2);
        var identity = new OperationIdentity.SessionIdentity(1, 1);
        assertTrue(NativeProfilingControl.active(identity, clock.get()));
        assertFalse(NativeProfilingControl.active(new OperationIdentity.SessionIdentity(2, 1), clock.get()));
        capture.record("NATIVE_PLANE", SESSION, bytes("sample-one\n"));
        capture.record("NATIVE_MVS", new DiagnosticContext(2, 1, 1), bytes("other-session\n"));
        capture.record("APP", SESSION, bytes("other-category\n"));
        clock.addAndGet(30_000_000_000L);
        assertFalse(NativeProfilingControl.active(identity, clock.get()));
        capture.record("NATIVE_MVS", SESSION, bytes("too-late\n"));
        String report = capture.export(false, 3);
        assertTrue(report.contains("state=COMPLETE elapsedMs=30000"));
        assertTrue(report.contains("appWideDroppedSinceStart=1"));
        assertTrue(report.contains("sample-one"));
        assertFalse(report.contains("other-session"));
        assertFalse(report.contains("other-category"));
        assertFalse(report.contains("too-late"));
    }

    @Test public void overflowingCaptureRetainsPrefixAndLatestWholeRecords() throws Exception {
        var clock = new AtomicLong(1);
        var capture = new PerformanceCapture(clock::get);
        capture.start(120, 1, "", Instant.EPOCH, 0);
        for (int i = 0; i < 110; i++) {
            clock.addAndGet(1_000_000_000L);
            capture.record("NATIVE_MVS", SESSION, bytes("record-" + i + ":" + "x".repeat(8192) + "\n"));
        }
        String report = capture.export(true, 0);
        assertTrue(report.contains("Performance Capture Schema: 2"));
        assertTrue(report.contains("record-0:"));
        assertTrue(report.contains("record-109:"));
        assertFalse(report.contains("record-40:"));
        assertTrue(report.contains("lastRecordMs=110000"));
        assertTrue(report.contains("omittedRecords="));
        assertTrue(report.indexOf("record-0:") < report.indexOf("record-109:"));
        var lines = report.lines().filter(s -> s.startsWith("record-")).toList();
        assertTrue(lines.stream().allMatch(s -> s.endsWith("x".repeat(8192))));
        assertTrue(report.contains("appWideDroppedSinceStart=0"));
    }

    @Test public void soakRetainsSparseSamplesAndSeparateEventsWithoutDetailedProfiling() throws Exception {
        var clock = new AtomicLong(1);
        var capture = new PerformanceCapture(clock::get);
        capture.start(30, 1, "", Instant.EPOCH, 0);
        capture.start(7200, 2, "", Instant.EPOCH, 0);
        var session = new DiagnosticContext(2, 1, 1);
        assertFalse(NativeProfilingControl.active(new OperationIdentity.SessionIdentity(1, 1), clock.get()));
        assertFalse(NativeProfilingControl.active(new OperationIdentity.SessionIdentity(2, 1), clock.get()));
        capture.record("NATIVE_PLANE", session, bytes("first-summary\n"));
        capture.record("NATIVE_PLANE", session, bytes("filtered-summary\n"));
        capture.record("NATIVE_MVS", session, bytes("decode-summary\n"));
        capture.record("FRAME_HEALTH", session, bytes("health-summary\n"));
        capture.record("FRAME_RECOVERY_TIMING", session, bytes("first-anomaly\n"));
        capture.record("FRAME_RECOVERY_TIMING", SESSION, bytes("other-session\n"));
        clock.addAndGet(120_000_000_000L);
        capture.record("NATIVE_PLANE", session, bytes("second-summary\n"));
        for (int i = 0; i < 80; i++) {
            capture.record("TRANSPORT_LIVENESS", session, bytes("event-" + i + ":" + "x".repeat(8192) + "\n"));
        }
        clock.set(7_200_000_000_001L);
        String report = capture.export(false, 0);
        assertTrue(report.contains("state=COMPLETE elapsedMs=7200000"));
        assertTrue(report.contains("mode=SOAK sampleIntervalMs=120000 filteredRecords=1"));
        assertTrue(report.contains("first-summary"));
        assertTrue(report.contains("second-summary"));
        assertTrue(report.contains("decode-summary"));
        assertTrue(report.contains("health-summary"));
        assertFalse(report.contains("filtered-summary"));
        assertFalse(report.contains("other-session"));
        assertTrue(report.contains("first-anomaly"));
        assertTrue(report.contains("event-79:"));
        assertFalse(report.contains("event-40:"));
        assertTrue(report.contains("eventOmittedRecords="));
        var match = java.util.regex.Pattern.compile("totalOccupiedBytes=(\\d+)").matcher(report);
        assertTrue(match.find());
        assertTrue(Integer.parseInt(match.group(1)) <= PerformanceCapture.MAX_BYTES);
        capture.clear();
        assertEquals("state=EMPTY", capture.status(false, 0));
    }

    @Test public void soakRetainsTwoHoursOfOrdinarySummariesDespiteEventAndDetailFlood() throws Exception {
        var clock = new AtomicLong(1);
        var capture = new PerformanceCapture(clock::get);
        capture.start(7200, 1, "", Instant.EPOCH, 0);
        for (int i = 0; i < 240; i++) {
            clock.set(2 + i * 30_000_000_000L);
            capture.record("NATIVE_SOAK", SESSION, bytes("soak-" + i + ":" + "x".repeat(1128) + "\n"));
            capture.record("FRAME_RECOVERY_TIMING", SESSION, bytes("event-" + i + ":" + "x".repeat(4096) + "\n"));
            capture.record("NATIVE_MVS", SESSION, bytes("sample-" + i + ":" + "x".repeat(4096) + "\n"));
        }
        String report = capture.export(true, 0);
        assertTrue(report.contains("summaryRecords=240"));
        assertTrue(report.contains("summaryOmittedRecords=0"));
        assertEquals(240L, report.lines().filter(line -> line.startsWith("soak-")).count());
        assertTrue(report.contains("soak-120:"));
        var match = java.util.regex.Pattern.compile("totalOccupiedBytes=(\\d+)").matcher(report);
        assertTrue(match.find());
        assertTrue(Integer.parseInt(match.group(1)) <= PerformanceCapture.MAX_BYTES);
    }

    @Test public void fixedBudgetOmissionsStopReplaceAndClearAreExplicit() throws Exception {
        var clock = new AtomicLong(1);
        var capture = new PerformanceCapture(clock::get);
        assertThrows(IOException.class, () -> capture.start(1, 1, "", Instant.EPOCH, 0));
        assertThrows(IOException.class, () -> capture.start(30, 0, "", Instant.EPOCH, 0));
        capture.start(120, 1, "", Instant.EPOCH, 0);
        capture.record("NATIVE_PLANE", SESSION, new byte[PerformanceCapture.MAX_BYTES]);
        capture.record("NATIVE_MVS", SESSION, bytes("omitted"));
        clock.addAndGet(1_000_000_000L);
        String report = capture.export(true, 0);
        assertTrue(report.contains("state=COMPLETE elapsedMs=1000"));
        assertTrue(report.contains("omittedRecords=1"));
        assertTrue(report.contains("omitted"));
        assertTrue(report.endsWith("omitted"));
        capture.record("NATIVE_MVS", SESSION, bytes("after-stop"));
        assertFalse(capture.export(false, 0).contains("after-stop"));
        capture.start(60, 1, "", Instant.EPOCH, 0);
        assertTrue(capture.status(false, 0).contains("records=0"));
        capture.clear();
        assertFalse(NativeProfilingControl.active(new OperationIdentity.SessionIdentity(1, 1), clock.get()));
        assertEquals("state=EMPTY", capture.status(false, 0));
    }
}
