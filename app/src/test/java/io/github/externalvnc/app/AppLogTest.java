package io.github.externalvnc.app;

import io.github.externalvnc.common.AuthMode;
import io.github.externalvnc.common.DesktopEvents;

import io.github.externalvnc.common.BusinessException;
import io.github.externalvnc.common.LogLevel;
import io.github.externalvnc.repo.manager.rfb.RfbClient;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.ByteArrayOutputStream;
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
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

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
        assertTrue(snapshot.contains("[WARN] [APP] default-warning"));
        assertTrue(snapshot.contains("[ERROR] [APP] default-error"));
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
        assertTrue(snapshot.contains("[ERROR] [CRASH] INTERNAL_ERROR cause=java.io.IOException"));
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
        assertTrue(snapshot.contains("[WARN] [RFB] AUTH_REJECTED"));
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
        assertTrue(snapshot.contains("[INFO] [FRAME_SYNC] Synchronized generation=1 sequence=7"));
        assertTrue(snapshot.contains("[WARN] [INPUT_QUEUE] Capacity reached peer=[IP]"));
        assertTrue(snapshot.contains("[INFO] [FRAME_HEALTH] state=SUSPECTED reason=PIXEL_PROGRESS_MISSING"));
        assertTrue(snapshot.contains("[INFO] [FRAME_RECOVERY] level=L3 epoch=2 generation=1"));
        assertTrue(snapshot.contains("[DEBUG] [APPLE_PUSH] action=RESUBSCRIBE_SENT"));
        assertTrue(snapshot.contains("[DEBUG] [MVS2] quant=1"));
        assertFalse(snapshot.contains("192.168.1.10"));
    }

    private AppLog newLog(File directory, LogLevel level) {
        return new AppLog(directory, level, error -> { throw new AssertionError(error); });
    }

    private String snapshotAfterWrites(AppLog log) throws Exception {
        CompletableFuture<String> snapshot = new CompletableFuture<>();
        log.runInBackground(() -> {
            try {
                snapshot.complete(log.snapshot());
            } catch (IOException error) {
                snapshot.completeExceptionally(error);
            }
        });
        return snapshot.get(5, TimeUnit.SECONDS);
    }
}
