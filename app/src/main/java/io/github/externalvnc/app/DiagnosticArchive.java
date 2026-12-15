package io.github.externalvnc.app;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

/** The two already-redacted, bounded snapshots; encoding and compression are outside the log writer. */
public record DiagnosticArchive(String fileName, String performanceCapture, String ordinaryLog) {
    public void write(OutputStream output) throws IOException {
        try (ZipOutputStream zip = new ZipOutputStream(output)) {
            writeEntry(zip, "performance-capture.txt", performanceCapture);
            writeEntry(zip, "ordinary-log.txt", ordinaryLog);
        }
    }

    private static void writeEntry(ZipOutputStream zip, String name, String content) throws IOException {
        zip.putNextEntry(new ZipEntry(name));
        zip.write(content.getBytes(StandardCharsets.UTF_8));
        zip.closeEntry();
    }
}
