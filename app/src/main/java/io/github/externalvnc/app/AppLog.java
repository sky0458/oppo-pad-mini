package io.github.externalvnc.app;

import io.github.externalvnc.common.BusinessException;
import io.github.externalvnc.common.LogLevel;

import java.io.BufferedReader;
import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.time.Instant;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeFormatterBuilder;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.function.Consumer;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** File storage for app-private, size-capped diagnostics. */
public final class AppLog {
    private static final int MAX_FILE_BYTES = 512 * 1024;
    private static final DateTimeFormatter TIME = new DateTimeFormatterBuilder().appendInstant(3).toFormatter();
    private static final Pattern LEGACY_LINE = Pattern.compile(
            "^(\\d{4}-\\d{2}-\\d{2}T\\d{2}:\\d{2}:\\d{2}\\.\\d{3}Z) \\[(APP|CONNECT|CRASH|DISPLAY|FPS|FRAME|INPUT|LOG|PERF|RENDER|RFB|UI)\\].*$");
    private static final Pattern CURRENT_LINE = Pattern.compile(
            "^\\d{4}-\\d{2}-\\d{2}T\\d{2}:\\d{2}:\\d{2}\\.\\d{3}Z \\[(DEBUG|INFO|WARN|ERROR)\\] \\[[A-Z][A-Z0-9_]*\\] .*$");
    private static final Pattern IPV6 = Pattern.compile(
            "(?i)(?<![a-z0-9_:])(?:[0-9a-f]{0,4}:){2,}[0-9a-f]{0,4}(?:\\.\\d{1,3}){0,3}(?:%[a-z0-9_.-]+)?(?![a-z0-9_:])");
    private static final Pattern IPV4 = Pattern.compile(
            "(?<![\\d.])(?:\\d{1,3}\\.){3}\\d{1,3}(?![\\d.])");

    private final File directory;
    private final Consumer<IOException> writeFailure;
    private final ExecutorService worker = Executors.newSingleThreadExecutor(task -> {
        Thread thread = new Thread(task, "app-diagnostics");
        thread.setDaemon(true);
        return thread;
    });
    private volatile LogLevel level;

    AppLog(File directory, LogLevel level, Consumer<IOException> writeFailure) {
        this.directory = directory;
        this.level = level;
        this.writeFailure = writeFailure;
    }

    public LogLevel level() {
        return level;
    }

    void setLevel(LogLevel level) {
        this.level = level;
    }

    public void log(LogLevel eventLevel, String category, String safeMessage) {
        if (!level.includes(eventLevel)) return;
        Instant time = Instant.now();
        runInBackground(() -> write(time, eventLevel, category, safeMessage));
    }

    public void runInBackground(Runnable task) {
        worker.execute(task);
    }

    void crash(Throwable error) {
        write(Instant.now(), LogLevel.ERROR, "CRASH",
                safeFailure(new BusinessException(BusinessException.Code.INTERNAL_ERROR, error)));
    }

    private void write(Instant time, LogLevel level, String category, String safeMessage) {
        try {
            append(time, level, category, safeMessage);
        } catch (IOException error) {
            writeFailure.accept(error);
        }
    }

    private void append(Instant time, LogLevel level, String category, String safeMessage) throws IOException {
        byte[] line = (TIME.format(time) + " [" + level + "] [" + category + "] "
                + redact(safeMessage) + "\n").getBytes(StandardCharsets.UTF_8);
        if (line.length > MAX_FILE_BYTES) throw new IOException("Diagnostic entry exceeds file limit");
        synchronized (this) {
            Files.createDirectories(directory.toPath());
            File current = file(0);
            if (current.length() + line.length > MAX_FILE_BYTES) rotate();
            Files.write(current.toPath(), line, StandardOpenOption.CREATE, StandardOpenOption.APPEND);
        }
    }

    /** Returns a consistent snapshot before the caller writes to any external destination. */
    public synchronized String snapshot() throws IOException {
        StringBuilder contents = new StringBuilder();
        for (int generation = 2; generation >= 0; generation--) {
            File source = file(generation);
            if (!source.isFile()) continue;
            try (BufferedReader reader = Files.newBufferedReader(source.toPath(), StandardCharsets.UTF_8)) {
                String line;
                while ((line = reader.readLine()) != null) {
                    if (CURRENT_LINE.matcher(line).matches()) {
                        contents.append(line).append('\n');
                    } else {
                        Matcher legacy = LEGACY_LINE.matcher(line);
                        if (legacy.matches()) {
                            contents.append(legacy.group(1)).append(" [").append(legacy.group(2))
                                    .append("] （旧版日志详情已隐藏）\n");
                        }
                    }
                }
            }
        }
        return contents.toString();
    }

    private File file(int generation) {
        return new File(directory, generation == 0 ? "external-vnc.log" : "external-vnc." + generation + ".log");
    }

    private void rotate() throws IOException {
        for (int generation = 1; generation >= 0; generation--) {
            File source = file(generation);
            if (source.exists()) {
                Files.move(source.toPath(), file(generation + 1).toPath(), StandardCopyOption.REPLACE_EXISTING);
            }
        }
    }

    public static String safeFailure(BusinessException failure) {
        StringBuilder message = new StringBuilder(failure.code().name());
        BusinessException.MissingCredentials missing = failure.missingCredentials();
        if (missing != null) {
            message.append(" phase=").append(missing.phase).append(" mode=").append(missing.mode)
                    .append(" missingUsername=").append(missing.username)
                    .append(" missingPassword=").append(missing.password);
        } else if (failure.authenticationMode() != null) {
            message.append(" phase=NEGOTIATION mode=").append(failure.authenticationMode());
        } else if (failure.encodingFailure() != null) {
            BusinessException.EncodingFailure codec = failure.encodingFailure();
            message.append(" encodingId=").append(codec.encodingId)
                    .append(" reason=").append(codec.reason);
        }
        Throwable cause = failure.getCause();
        if (cause != null) {
            message.append(" cause=").append(cause.getClass().getName());
            StackTraceElement[] frames = cause.getStackTrace();
            for (int i = 0; i < Math.min(12, frames.length); i++) {
                StackTraceElement frame = frames[i];
                message.append(" at ").append(frame.getClassName()).append('.')
                        .append(frame.getMethodName()).append(':').append(frame.getLineNumber());
            }
        }
        return message.toString();
    }

    private static String redact(String input) {
        String withoutV6 = IPV6.matcher(input).replaceAll("[IP]");
        return IPV4.matcher(withoutV6).replaceAll("[IP]").replace('\n', ' ').replace('\r', ' ');
    }
}
