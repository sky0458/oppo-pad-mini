package io.github.externalvnc.app;

import java.io.BufferedReader;
import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;

/** Three generations of one bounded log channel, accessed by AppLog under its file monitor. */
final class DiagnosticRetention {
    private static final int LAST = 2;
    private final File directory;
    private final String prefix;
    private final int maxBytes;
    private final AtomicInteger dropped = new AtomicInteger();
    private long rotations, evicted;

    DiagnosticRetention(File directory, String prefix, int maxBytes) {
        this.directory = directory;
        this.prefix = prefix;
        this.maxBytes = maxBytes;
    }

    void append(byte[] bytes) throws IOException {
        if (bytes.length > maxBytes) throw new IOException("Diagnostic entry exceeds file limit");
        Files.createDirectories(directory.toPath());
        File current = file(0);
        if (current.length() + bytes.length > maxBytes) rotate();
        Files.write(current.toPath(), bytes, StandardOpenOption.CREATE, StandardOpenOption.APPEND);
    }

    private File file(int generation) {
        return new File(directory, generation == 0 ? prefix + ".log" : prefix + "." + generation + ".log");
    }

    private void rotate() throws IOException {
        boolean evicting = file(LAST).isFile();
        for (int generation = LAST - 1; generation >= 0; generation--) {
            File source = file(generation);
            if (source.exists()) Files.move(source.toPath(), file(generation + 1).toPath(), StandardCopyOption.REPLACE_EXISTING);
        }
        rotations++;
        if (evicting) evicted++;
    }

    void read(Consumer<String> append) throws IOException {
        for (int generation = LAST; generation >= 0; generation--) {
            File source = file(generation);
            if (!source.isFile()) continue;
            try (BufferedReader reader = Files.newBufferedReader(source.toPath(), StandardCharsets.UTF_8)) {
                String line;
                while ((line = reader.readLine()) != null) append.accept(line);
            }
        }
    }

    void clear() throws IOException {
        for (int generation = LAST; generation >= 0; generation--) Files.deleteIfExists(file(generation).toPath());
        dropped.set(0);
    }

    void drop() { dropped.incrementAndGet(); }
    int dropped() { return dropped.get(); }
    long rotations() { return rotations; }
    long evicted() { return evicted; }
}
