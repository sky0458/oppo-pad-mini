package io.github.externalvnc.app;

import io.github.externalvnc.common.AuthMode;
import io.github.externalvnc.common.DesktopEvents;
import io.github.externalvnc.common.DiagnosticContext;
import io.github.externalvnc.app.AppLog.Scope;
import io.github.externalvnc.app.AppLog.Selection;

import io.github.externalvnc.common.BusinessException;
import io.github.externalvnc.common.LogLevel;
import io.github.externalvnc.repo.manager.rfb.RfbClient;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.ByteArrayOutputStream;
import java.io.ByteArrayInputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.File;
import java.io.IOException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.zip.ZipInputStream;

import static org.junit.Assert.*;

public class AppLogTest {
    @Rule public TemporaryFolder files = new TemporaryFolder();

    @Test public void filtersAtSubmissionAndFallsBackToWarn() throws Exception {
        assertEquals(LogLevel.WARN, LogLevel.fromPreference(null));
        assertEquals(LogLevel.WARN, LogLevel.fromPreference("UNKNOWN"));
        assertEquals(LogLevel.WARN, LogLevel.fromPreference(3));

        AppLog log = newLog(files.newFolder(), LogLevel.fromPreference(null));
        log.log(LogLevel.DEBUG, "FRAME", "hidden-debug");
        log.log(LogLevel.INFO, "APP", "hidden-info");
        log.log(LogLevel.WARN, "APP", "default-warning");
        log.log(LogLevel.ERROR, "APP", "default-error");

        for (LogLevel threshold : LogLevel.values()) {
            log.setLevel(LogLevel.fromPreference(threshold.name()));
            for (LogLevel event : LogLevel.values()) {
                log.log(event, "APP", threshold + "-threshold:" + event + "-event");
            }
        }

        String snapshot = snapshotAfterWrites(log);
        assertFalse(snapshot.contains("hidden-"));
        assertTrue(hasRecord(snapshot, "[WARN] [APP]", "default-warning"));
        assertTrue(hasRecord(snapshot, "[ERROR] [APP]", "default-error"));
        for (LogLevel threshold : LogLevel.values()) {
            for (LogLevel event : LogLevel.values()) {
                assertEquals(event.ordinal() >= threshold.ordinal(),
                        snapshot.contains(threshold + "-threshold:" + event + "-event"));
            }
        }
    }

    @Test public void preservesRotationOrderAndFileLimit() throws Exception {
        File directory = files.newFolder();
        AppLog log = newLog(directory, LogLevel.WARN);
        String padding = "x".repeat(280 * 1024);
        for (int index = 1; index <= 4; index++) {
            log.log(LogLevel.WARN, "APP", "record-" + index + " " + padding);
        }
        String snapshot = snapshotAfterWrites(log);
        assertFalse(snapshot.contains("record-1"));
        assertTrue(snapshot.indexOf("record-2") >= 0);
        assertTrue(snapshot.indexOf("record-2") < snapshot.indexOf("record-3"));
        assertTrue(snapshot.indexOf("record-3") < snapshot.indexOf("record-4"));
        File[] generations = directory.listFiles();
        assertNotNull(generations);
        assertEquals(3, generations.length);
        for (File file : generations) assertTrue(file.length() <= 512L * 1024);
    }

    @Test public void protectsAddressesAndExceptionTextInFilesAndSnapshots() throws Exception {
        File directory = files.newFolder();
        File current = new File(directory, "external-vnc.log");
        String legacy = "2025-01-02T03:04:05.000Z [UI] legacy-host.local\n"
                + "unstructured legacy exception data\n";
        Files.write(current.toPath(), legacy.getBytes(StandardCharsets.UTF_8));
        AppLog log = newLog(directory, LogLevel.INFO);
        log.log(LogLevel.INFO, "APP", "10.0.0.8 [2001:db8::1]:5900 fe80::1%wlan0 ::ffff:192.0.2.1");
        log.crash(new IOException("credential-example at private.example", new IOException("cause-secret")));
        String snapshot = snapshotAfterWrites(log);
        assertTrue(snapshot.contains("2025-01-02T03:04:05.000Z [UI]"));
        assertTrue(snapshot.contains("[IP] [[IP]]:5900 [IP] [IP]"));
        assertTrue(hasRecord(snapshot, "[ERROR] [CRASH]", "INTERNAL_ERROR cause=java.io.IOException"));
        assertFalse(snapshot.contains("legacy-host.local"));
        assertFalse(snapshot.contains("unstructured legacy"));
        String file = new String(Files.readAllBytes(current.toPath()), StandardCharsets.UTF_8);
        for (String sensitive : List.of("10.0.0.8", "2001:db8", "fe80", "192.0.2.1", "wlan0",
                "credential-example", "private.example", "cause-secret")) {
            assertFalse(sensitive, snapshot.contains(sensitive));
            assertFalse(sensitive, file.contains(sensitive));
        }
    }

    @Test public void rejectedVncAuthenticationHasOneSafeErrorRecord() throws Exception {
        AppLog log = newLog(files.newFolder(), LogLevel.WARN);
        List<BusinessException.Code> failures = new ArrayList<>();
        ExecutorService peer = Executors.newSingleThreadExecutor();
        try (ServerSocket server = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
            server.setSoTimeout(5000);
            Future<Void> response = peer.submit(() -> {
                try (Socket connection = server.accept()) {
                    connection.setSoTimeout(5000);
                    DataOutputStream output = new DataOutputStream(connection.getOutputStream());
                    DataInputStream input = new DataInputStream(connection.getInputStream());
                    output.write("RFB 003.008\n".getBytes(StandardCharsets.US_ASCII));
                    input.readFully(new byte[12]);
                    output.write(new byte[]{1, 2});
                    assertEquals(2, input.readUnsignedByte());
                    output.write(new byte[16]);
                    input.readFully(new byte[16]);
                    byte[] reason = "server-supplied private.example".getBytes(StandardCharsets.UTF_8);
                    ByteArrayOutputStream packet = new ByteArrayOutputStream();
                    DataOutputStream result = new DataOutputStream(packet);
                    result.writeInt(1);
                    result.writeInt(reason.length);
                    result.write(reason);
                    output.write(packet.toByteArray());
                }
                return null;
            });

            RfbClient client = new RfbClient(server.getInetAddress().getHostAddress(),
                    server.getLocalPort(), "", "fixture-password", AuthMode.VNC_PASSWORD,
                    new DesktopEvents() {
                        @Override public void onConnected(String name, int w, int h) {
                            fail("Rejected session should not connect");
                        }
                        @Override public void onFrame(int w, int h, int[] pixels) { }
                        @Override public void onError(BusinessException error) {
                            failures.add(error.code());
                            log.log(LogLevel.WARN, "RFB", AppLog.safeFailure(error));
                        }
                        @Override public void onDisconnected() { }
                        @Override public void onDiagnostic(LogLevel level, String message) {
                            log.log(level, "RFB", message);
                        }
                    });
            client.runBlocking();
            response.get(5, TimeUnit.SECONDS);
        } finally {
            peer.shutdownNow();
        }
        assertEquals(List.of(BusinessException.Code.AUTH_REJECTED), failures);
        String snapshot = snapshotAfterWrites(log);
        assertEquals(1L, snapshot.lines().count());
        assertTrue(hasRecord(snapshot, "[WARN] [RFB]", "AUTH_REJECTED"));
        assertFalse(snapshot.contains("private.example"));
        assertFalse(snapshot.contains("fixture-password"));
    }

    @Test public void exportsCategoriesWithUnderscoresAndDigitsAndPreservesRedaction() throws Exception {
        // UT-29 & UT-30: categories with underscores/digits export intact while defaults and IP redaction stay intact.
        assertEquals(LogLevel.WARN, LogLevel.fromPreference(null));
        AppLog log = newLog(files.newFolder(), LogLevel.DEBUG);
        log.log(LogLevel.INFO, "FRAME_SYNC", "Synchronized generation=1 sequence=7");
        log.log(LogLevel.WARN, "INPUT_QUEUE", "Capacity reached peer=192.168.1.10");
        log.log(LogLevel.INFO, "FRAME_HEALTH", "state=SUSPECTED reason=PIXEL_PROGRESS_MISSING");
        log.log(LogLevel.INFO, "FRAME_RECOVERY", "level=L3 epoch=2 generation=1");
        log.log(LogLevel.DEBUG, "APPLE_PUSH", "action=RESUBSCRIBE_SENT");
        log.log(LogLevel.DEBUG, "MVS2", "quant=1");

        String snapshot = snapshotAfterWrites(log);
        assertTrue(hasRecord(snapshot, "[INFO] [FRAME_SYNC]", "Synchronized generation=1 sequence=7"));
        assertTrue(hasRecord(snapshot, "[WARN] [INPUT_QUEUE]", "Capacity reached peer=[IP]"));
        assertTrue(hasRecord(snapshot, "[INFO] [FRAME_HEALTH]", "state=SUSPECTED reason=PIXEL_PROGRESS_MISSING"));
        assertTrue(hasRecord(snapshot, "[INFO] [FRAME_RECOVERY]", "level=L3 epoch=2 generation=1"));
        assertTrue(hasRecord(snapshot, "[DEBUG] [APPLE_PUSH]", "action=RESUBSCRIBE_SENT"));
        assertTrue(hasRecord(snapshot, "[DEBUG] [MVS2]", "quant=1"));
        assertFalse(snapshot.contains("192.168.1.10"));
    }


    @Test public void isolatesBuildsRunsAndSessionsAfterUpgrade() throws Exception {
        File directory = files.newFolder();
        var legacy = directory.toPath().resolve("external-vnc.log");
        Files.write(legacy, "2026-12-01T00:00:00.000Z [WARN] [APP] preceding-run\n".getBytes(StandardCharsets.UTF_8));
        AppLog previous = new AppLog(directory, LogLevel.WARN, build("0.16.0", 22), AppLogTest::unexpected);
        previous.log(LogLevel.WARN, "APP", "earlier-build");
        snapshotAfterWrites(previous);

        AppLog log = newLog(directory, LogLevel.ERROR);
        assertNotEquals(previous.runId(), log.runId());
        DiagnosticContext first = new DiagnosticContext(1, 4, 2);
        DiagnosticContext reconnected = new DiagnosticContext(1, 5, 3);
        log.log(LogLevel.INFO, "APP", DiagnosticContext.APP, true, "event=APP_START");
        log.log(LogLevel.INFO, "CONNECT", first, true, "event=TRANSPORT_START");
        log.log(LogLevel.DEBUG, "FRAME", first, false, "hidden-frame");
        log.log(LogLevel.ERROR, "FRAME", reconnected, false, "after-reconnect");
        log.log(LogLevel.ERROR, "CONNECT", new DiagnosticContext(2, 6, 1), false, "independent-session");

        String current = log.snapshot(new Selection(Scope.CURRENT_RUN, DiagnosticContext.APP), true);
        assertTrue(current.contains("event=APP_START"));
        assertTrue(current.contains("event=EXPORT scope=CURRENT_RUN"));
        assertTrue(current.contains("independent-session"));
        assertFalse(current.contains("earlier-build"));
        assertFalse(current.contains("preceding-run"));
        assertFalse(current.contains("hidden-frame"));

        String session = log.snapshot(new Selection(Scope.CURRENT_SESSION, reconnected), true);
        assertTrue(session.contains("session=1 epoch=4 generation=2 | event=TRANSPORT_START"));
        assertTrue(session.contains("session=1 epoch=5 generation=3 | after-reconnect"));
        assertFalse(session.contains("independent-session"));
        assertFalse(session.contains("event=APP_START"));

        String history = log.snapshot(new Selection(Scope.ALL_HISTORY, DiagnosticContext.APP), true);
        assertTrue(history.contains("Mixed Builds: true"));
        assertTrue(history.contains("Legacy Records: true"));
        assertTrue(history.contains("[LEGACY]"));
        assertTrue(history.contains("earlier-build"));
        assertTrue(history.contains("preceding-run"));

        log.clear();
        String cleared = snapshotAfterWrites(log);
        assertTrue(cleared.contains("event=LOGS_CLEARED"));
        assertFalse(cleared.contains("earlier-build"));
        assertFalse(cleared.contains("after-reconnect"));
    }

    @Test public void performanceRotationPreservesSessionEventsAndExportRanges() throws Exception {
        var log = newLog(files.newFolder(), LogLevel.WARN);
        var session = new DiagnosticContext(12, 0, 0);
        var transport = new DiagnosticContext(12, 4, 1);
        log.log(LogLevel.INFO, "APP", DiagnosticContext.APP, true, "event=APP_START");
        log.log(LogLevel.INFO, "CONNECT", session, true, "event=SESSION_START");
        log.log(LogLevel.INFO, "CONNECT", transport, true, "event=TRANSPORT_CONNECTED");
        log.log(LogLevel.INFO, "CODEC", transport, false, "SetEncodings effective=COMPATIBLE baseFormat=RGB888");
        String payload = "r".repeat(280 * 1024);
        for (int segment = 0; segment < 5; segment++) log.log(LogLevel.WARN, "FRAME", transport, false, payload);

        var current = log.snapshot(new Selection(Scope.CURRENT_RUN, DiagnosticContext.APP), true);
        assertTrue(current.contains("event=APP_START"));
        assertTrue(current.contains("event=TRANSPORT_CONNECTED"));
        assertTrue(current.contains("SetEncodings effective=COMPATIBLE baseFormat=RGB888"));
        assertTrue(current.contains("App Run Start: "));
        assertTrue(current.contains("Session Timing ID: 12"));
        assertTrue(current.contains("Latest Connection Epoch: 4"));
        assertTrue(current.contains("Run Start Record Retained In Export: true"));
        assertTrue(current.contains("Performance Rotations This Run: 4"));
        assertTrue(current.contains("Session Events Rotations This Run: 0"));
        assertTrue(current.contains("Performance Time Range: 20"));
        assertTrue(current.contains("Session Events Time Range: 20"));
        assertTrue(current.contains("Performance Evicted Segments This Run: 2"));
    }

    @Test public void inputActivitySurvivesPerformanceRotationWithoutChangingLogLevel() throws Exception {
        var log = newLog(files.newFolder(), LogLevel.DEBUG);
        log.log(LogLevel.DEBUG, "INPUT_ACTIVITY", "capturedSamples=9");
        String payload = "r".repeat(280 * 1024);
        for (int i = 0; i < 5; i++) log.log(LogLevel.DEBUG, "FRAME", payload);
        var export = log.snapshot(new Selection(Scope.CURRENT_RUN, DiagnosticContext.APP), true);
        assertTrue(hasRecord(export, "[DEBUG] [INPUT_ACTIVITY]", "capturedSamples=9"));
        assertTrue(export.contains("Input Activity Rotations This Run: 0"));
        log.setLevel(LogLevel.WARN);
        log.log(LogLevel.DEBUG, "INPUT_ACTIVITY", "capturedSamples=10");
        assertFalse(snapshotAfterWrites(log).contains("capturedSamples=10"));
        log.clear();
        assertFalse(snapshotAfterWrites(log).contains("capturedSamples=9"));
    }

    @Test public void concurrentExportsUseSeparateOrderedSnapshotsAroundRotation() throws Exception {
        AppLog log = newLog(files.newFolder(), LogLevel.WARN);
        DiagnosticContext current = new DiagnosticContext(1, 2, 3);
        String payload = "z".repeat(280 * 1024);
        log.log(LogLevel.WARN, "FRAME", current, false, "first " + payload);
        log.log(LogLevel.WARN, "FRAME", current, false, "second " + payload);
        log.log(LogLevel.WARN, "FRAME", current, false, "third " + payload);
        ExecutorService exporters = Executors.newFixedThreadPool(2);
        try {
            var run = exporters.submit(() -> log.snapshot(new Selection(Scope.CURRENT_RUN, DiagnosticContext.APP), true));
            var session = exporters.submit(() -> log.snapshot(new Selection(Scope.CURRENT_SESSION, current), true));
            log.log(LogLevel.WARN, "FRAME", current, false, "fourth " + payload);
            assertTrue(run.get(6, TimeUnit.SECONDS).contains("event=EXPORT scope=CURRENT_RUN"));
            assertTrue(session.get(6, TimeUnit.SECONDS).contains("event=EXPORT scope=CURRENT_SESSION"));
            String remaining = snapshotAfterWrites(log);
            assertFalse(remaining.contains(" | first "));
            assertTrue(remaining.contains(" | fourth "));
        } finally {
            exporters.shutdownNow();
        }
    }

    @Test public void diagnosticZipPairsRedactedCurrentRunAndCapture() throws Exception {
        var log = newLog(files.newFolder(), LogLevel.WARN);
        var session = new DiagnosticContext(7, 1, 2);
        log.log(LogLevel.INFO, "CONNECT", session, true, "event=SESSION_START");
        var request = log.prepareArchive(session, "network=operator_unlabelled");
        assertTrue(request.waitNs() > 0);
        assertEquals(LogLevel.WARN, log.level()); // No preference change.
        log.log(LogLevel.DEBUG, "NATIVE_PLANE", session, false, "sample here 192.168.1.25");
        log.log(LogLevel.DEBUG, "NATIVE_PLANE", new DiagnosticContext(8, 1, 2), false, "other session");
        log.log(LogLevel.WARN, "APP", "ordinary line");
        log.performanceCaptureStatus(true);
        assertFalse(log.includes(LogLevel.DEBUG));
        var bundle = log.archive(request);
        assertTrue(bundle.fileName().matches("external-vnc-v0\\.16\\.1-0123456789ab-.*\\.zip"));
        var bytes = new ByteArrayOutputStream();
        bundle.write(bytes);
        try (var zip = new ZipInputStream(new ByteArrayInputStream(bytes.toByteArray()))) {
            assertEquals("performance-capture.txt", zip.getNextEntry().getName());
            var sampled = new String(zip.readAllBytes(), StandardCharsets.UTF_8);
            assertTrue(sampled.contains("Capture Session: 7"));
            assertTrue(sampled.contains("Run ID: " + log.runId()));
            assertTrue(sampled.contains("sample here"));
            assertFalse(sampled.contains("192.168.1.25"));
            assertFalse(sampled.contains("other session"));
            assertEquals("ordinary-log.txt", zip.getNextEntry().getName());
            var ordinary = new String(zip.readAllBytes(), StandardCharsets.UTF_8);
            assertTrue(ordinary.contains("Run ID: " + log.runId()));
            assertTrue(ordinary.contains("ordinary line"));
            assertFalse(ordinary.contains("192.168.1.25"));
            assertTrue(ordinary.contains("event=EXPORT scope=DIAGNOSTIC_ZIP"));
            assertNull(zip.getNextEntry());
        }
        assertEquals(0, log.prepareArchive(DiagnosticContext.APP, "").waitNs()); // Can export after disconnect.
        log.clear();
        assertThrows(IOException.class, () -> log.archive(request));
        assertThrows(IOException.class, () -> log.prepareArchive(DiagnosticContext.APP, ""));
    }

    @Test public void diagnosticZipRejectsEmptyOrReplacedCapture() throws Exception {
        var log = newLog(files.newFolder(), LogLevel.DEBUG);
        var context = new DiagnosticContext(3, 1, 2);
        var first = log.prepareArchive(context, "");
        assertThrows(IOException.class, () -> log.archive(first));
        log.startPerformanceCapture(30, context, "", CaptureScene.MIXED);
        log.log(LogLevel.DEBUG, "NATIVE_PLANE", context, false, "fresh sample");
        var second = log.prepareArchive(context, "");
        assertEquals(0, second.waitNs());
        assertThrows(IOException.class, () -> log.archive(first));
        assertTrue(log.archive(second).performanceCapture().contains("fresh sample"));
        log.clear();
    }

    private static boolean hasRecord(String snapshot, String label, String message) {
        return snapshot.lines().anyMatch(line -> line.contains(label) && line.contains(" | " + message));
    }

    private static AppBuildInfo build(String version, int code) {
        return new AppBuildInfo("External VNC", "io.github.externalvnc", version, code, "0123456789abcdef",
                "2026-12-05T00:00:00Z", "debug", "CLEAN", "15", 35);
    }

    private static void unexpected(IOException error) { throw new AssertionError(error); }

    private AppLog newLog(File directory, LogLevel level) {
        return new AppLog(directory, level, build("0.16.1", 23), AppLogTest::unexpected);
    }

    private String snapshotAfterWrites(AppLog log) throws Exception {
        return log.snapshot(new Selection(Scope.ALL_HISTORY, DiagnosticContext.APP), false);
    }
}
