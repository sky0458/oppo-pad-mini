package io.github.externalvnc.app;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

/** Already-redacted, bounded snapshots; no empty entry masquerades as a performance capture. */
public record DiagnosticArchive(String fileName, String performanceCapture, String ordinaryLog, CaptureStatus status) {
    public enum CaptureStatus { AVAILABLE, NO_CURRENT_SESSION, CAPTURE_EMPTY, CAPTURE_REPLACED_OR_CLEARED }

    public boolean hasPerformanceCapture() { return status == CaptureStatus.AVAILABLE; }

    public void write(OutputStream output) throws IOException {
        try (ZipOutputStream zip = new ZipOutputStream(output)) {
            if (hasPerformanceCapture()) {
                writeEntry(zip, "performance-capture.txt", performanceCapture);
            } else {
                writeEntry(zip, "performance-capture-unavailable.txt",
                        "Performance Capture: UNAVAILABLE\nReason: " + status.name()
                        + "\nNo earlier or replacement performance capture was substituted.\n"
                        + "The scope and time range of the ordinary logs are recorded in ordinary-log.txt.\n");
            }
            writeEntry(zip, "ordinary-log.txt", ordinaryLog);
        }
    }

    private static void writeEntry(ZipOutputStream zip, String name, String content) throws IOException {
        zip.putNextEntry(new ZipEntry(name));
        zip.write(content.getBytes(StandardCharsets.UTF_8));
        zip.closeEntry();
    }
}
