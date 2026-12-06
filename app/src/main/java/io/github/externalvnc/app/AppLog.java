package io.github.externalvnc.app;

import io.github.externalvnc.common.BusinessException;
import io.github.externalvnc.common.DiagnosticContext;
import io.github.externalvnc.common.LogLevel;

import java.io.BufferedReader;
import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeFormatterBuilder;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Locale;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Future;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.Semaphore;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** File storage for app-private, size-capped diagnostics. */
public final class AppLog {
    public enum Scope { CURRENT_RUN, CURRENT_SESSION, ALL_HISTORY }

    public record Selection(Scope scope, DiagnosticContext context) { }

    private static final int MAX_FILE_BYTES = 512 * 1024;
    private static final int ORDINARY_TASK_LIMIT = 512;
    private static final int SESSION_TIMES_LIMIT = 16;
    private static final DateTimeFormatter TIME = new DateTimeFormatterBuilder().appendInstant(3).toFormatter();
    private static final DateTimeFormatter FILE_TIME = DateTimeFormatter
            .ofPattern("yyyyMMdd-HHmmss", Locale.ROOT);
    private static final Pattern IDENTIFIED_LINE = Pattern.compile(
            "^(\\S+) \\[(DEBUG|INFO|WARN|ERROR)\\] \\[[A-Z][A-Z0-9_]*\\] @v1 "
                    + "(version=\\S+ versionCode=\\S+ buildSha=\\S+ buildTime=\\S+ buildType=\\S+ worktree=\\S+) "
                    + "runId=(\\S+) session=(\\d+) epoch=\\d+ generation=\\d+ \\| .*$");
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
    private final AppBuildInfo build;
    private final Instant runStarted = Instant.now();
    private final String runId = UUID.randomUUID().toString();
    private final String buildFields;
    private final Map<Long, SessionTimes> sessionTimes = new LinkedHashMap<>();
    private long latestSession, rotations, evictedSegments, clearCount;
    private final Semaphore ordinarySlots = new Semaphore(ORDINARY_TASK_LIMIT);
    private final AtomicInteger dropped = new AtomicInteger();
    private final ThreadPoolExecutor worker = new ThreadPoolExecutor(1, 1, 0, TimeUnit.SECONDS,
            new ArrayBlockingQueue<>(ORDINARY_TASK_LIMIT + 32), task -> {
                Thread thread = new Thread(task, "app-diagnostics");
                thread.setDaemon(true);
                return thread;
            });
    private volatile LogLevel level;

    AppLog(File directory, LogLevel level, AppBuildInfo build, Consumer<IOException> writeFailure) {
        this.directory = directory;
        this.level = level;
        this.build = build;
        this.writeFailure = writeFailure;
        buildFields = "version=" + build.versionName() + " versionCode=" + build.versionCode()
                + " buildSha=" + build.commitSha() + " buildTime=" + build.buildTime()
                + " buildType=" + build.buildType() + " worktree=" + build.worktree();
    }

    public String runId() { return runId; }

    public LogLevel level() { return level; }

    void setLevel(LogLevel level) { this.level = level; }

    public void log(LogLevel eventLevel, String category, String message) {
        log(eventLevel, category, DiagnosticContext.APP, false, message);
    }

    public void log(LogLevel eventLevel, String category, DiagnosticContext context,
                    boolean essential, String message) {
        if (!essential && !level.includes(eventLevel)) return;
        if (!essential && !ordinarySlots.tryAcquire()) {
            dropped.incrementAndGet();
            return;
        }
        Instant time = Instant.now();
        try {
            worker.execute(() -> {
                try {
                    write(time, eventLevel, category, context, message);
                } finally {
                    if (!essential) ordinarySlots.release();
                }
            });
        } catch (RejectedExecutionException full) {
            if (!essential) ordinarySlots.release();
            dropped.incrementAndGet();
            if (essential) writeFailure.accept(new IOException("Diagnostic queue is full", full));
        }
    }

    void crash(Throwable error) {
        write(Instant.now(), LogLevel.ERROR, "CRASH", DiagnosticContext.APP,
                safeFailure(new BusinessException(BusinessException.Code.INTERNAL_ERROR, error)));
    }

    private void write(Instant time, LogLevel level, String category, DiagnosticContext context, String message) {
        try {
            append(time, level, category, context, message);
        } catch (IOException error) {
            writeFailure.accept(error);
        }
    }

    private synchronized void append(Instant time, LogLevel level, String category,
                                     DiagnosticContext context, String message) throws IOException {
        if ("CONNECT".equals(category)) recordSessionTimes(context, message, time);
        String line = TIME.format(time) + " [" + level + "] [" + category + "] @v1 " + buildFields
                + " runId=" + runId + " session=" + context.sessionId() + " epoch=" + context.epoch()
                + " generation=" + context.frameGeneration() + " | " + redact(message) + "\n";
        byte[] bytes = line.getBytes(StandardCharsets.UTF_8);
        if (bytes.length > MAX_FILE_BYTES) throw new IOException("Diagnostic entry exceeds file limit");
        Files.createDirectories(directory.toPath());
        File current = file(0);
        if (current.length() + bytes.length > MAX_FILE_BYTES) rotate();
        Files.write(current.toPath(), bytes, StandardOpenOption.CREATE, StandardOpenOption.APPEND);
    }

    private record SessionTimes(Instant started, Instant connected, long epoch) { }

    private void recordSessionTimes(DiagnosticContext context, String message, Instant time) {
        long session = context.sessionId();
        if (message.startsWith("event=SESSION_START")) {
            latestSession = session;
            sessionTimes.put(session, new SessionTimes(time, null, 0));
            if (sessionTimes.size() > SESSION_TIMES_LIMIT) sessionTimes.remove(sessionTimes.keySet().iterator().next());
        } else if (message.startsWith("event=TRANSPORT_CONNECTED")) {
            var recorded = sessionTimes.get(session);
            if (recorded != null) sessionTimes.put(session, new SessionTimes(recorded.started(), time, context.epoch()));
        }
    }

    private static String timeField(Instant time) { return time == null ? AppBuildInfo.UNKNOWN : TIME.format(time); }

    private String sessionSummary(Selection selection) {
        long requested = selection.context().sessionId();
        long session = requested > 0 ? requested : latestSession;
        var recorded = sessionTimes.get(session);
        if (recorded == null) return "\nSession Start: " + AppBuildInfo.UNKNOWN;
        return "\nSession Timing ID: " + session
                + "\nSession Start: " + timeField(recorded.started())
                + "\nLatest Connection: " + timeField(recorded.connected())
                + "\nLatest Connection Epoch: " + recorded.epoch();
    }

    public String exportName() {
        return "external-vnc-v" + build.versionName() + "-" + build.shortCommit() + "-"
                + FILE_TIME.format(Instant.now().atZone(ZoneId.systemDefault())) + ".txt";
    }

    /** Call from I/O work. The ordered writer creates the snapshot without doing any document I/O. */
    public String snapshot(Selection selection, boolean exporting) throws IOException {
        return awaitOrdered(() -> {
            Instant time = Instant.now();
            if (exporting) {
                append(time, LogLevel.INFO, "LOG", selection.context(),
                        "event=EXPORT scope=" + selection.scope());
            }
            return readRetained(selection, exporting ? time : null);
        });
    }

    public void clear() throws IOException {
        awaitOrdered(() -> {
            clearRetained();
            return null;
        });
    }

    private synchronized void clearRetained() throws IOException {
        for (int generation = 2; generation >= 0; generation--) Files.deleteIfExists(file(generation).toPath());
        dropped.set(0);
        clearCount++;
        append(Instant.now(), LogLevel.INFO, "LOG", DiagnosticContext.APP, "event=LOGS_CLEARED");
    }

    private <T> T awaitOrdered(Callable<T> task) throws IOException {
        Future<T> future;
        try {
            future = worker.submit(task);
        } catch (RejectedExecutionException full) {
            throw new IOException("Diagnostic queue is full", full);
        }
        try {
            return future.get(5, TimeUnit.SECONDS);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            future.cancel(true);
            throw new IOException("Diagnostic read interrupted", interrupted);
        } catch (TimeoutException timeout) {
            future.cancel(true);
            worker.purge();
            throw new IOException("Diagnostic snapshot timed out", timeout);
        } catch (ExecutionException failure) {
            throw new IOException("Diagnostic operation failed", failure);
        }
    }

    private synchronized String readRetained(Selection selection, Instant exportedAt) throws IOException {
        Snapshot snapshot = new Snapshot(selection);
        for (int generation = 2; generation >= 0; generation--) {
            File source = file(generation);
            if (!source.isFile()) continue;
            try (BufferedReader reader = Files.newBufferedReader(source.toPath(), StandardCharsets.UTF_8)) {
                String line;
                while ((line = reader.readLine()) != null) snapshot.add(line);
            }
        }
        if (exportedAt == null) return snapshot.contents.toString();
        return build.diagnosticSummary()
                + "\nExport Scope: " + selection.scope() + "\nExport Time: " + TIME.format(exportedAt)
                + "\nRun ID: " + runId + "\nApp Run Start: " + TIME.format(runStarted)
                + "\nLog Time Range: " + snapshot.timeRange() + sessionSummary(selection)
                + "\nRun Start Record Retained In Export: " + snapshot.runStartRetained
                + "\nRotations This Run: " + rotations + "\nEvicted Segments This Run: " + evictedSegments
                + "\nClears This Run: " + clearCount
                + "\nMixed Builds: " + (snapshot.builds.size() > 1)
                + "\nLegacy Records: " + snapshot.legacy + "\nDropped This Run: " + dropped.get()
                + "\n\n" + snapshot.contents;
    }

    private final class Snapshot {
        private final Selection selection;
        private final StringBuilder contents = new StringBuilder();
        private final Set<String> builds = new HashSet<>();
        private String first, last;
        private boolean legacy, runStartRetained;

        Snapshot(Selection selection) { this.selection = selection; }

        private boolean includes(Matcher entry) {
            return switch (selection.scope()) {
                case CURRENT_RUN -> runId.equals(entry.group(4));
                case CURRENT_SESSION -> runId.equals(entry.group(4)) && selection.context().sessionId() > 0
                        && Long.toString(selection.context().sessionId()).equals(entry.group(5));
                case ALL_HISTORY -> true;
            };
        }

        void add(String line) {
            Matcher identified = IDENTIFIED_LINE.matcher(line);
            if (identified.matches()) {
                if (includes(identified)) {
                    builds.add(identified.group(3));
                    if (runId.equals(identified.group(4)) && line.contains(" | event=APP_START"))
                        runStartRetained = true;
                    appendLine(identified.group(1), line);
                }
            } else if (selection.scope() == Scope.ALL_HISTORY) {
                addLegacy(line);
            }
        }

        private void addLegacy(String line) {
            if (CURRENT_LINE.matcher(line).matches()) {
                legacy = true;
                appendLine(line.substring(0, 24), "[LEGACY] " + redact(line));
                return;
            }
            Matcher old = LEGACY_LINE.matcher(line);
            if (old.matches()) {
                legacy = true;
                appendLine(old.group(1), "[LEGACY] " + old.group(1) + " [" + old.group(2)
                        + "] （旧版日志详情已隐藏）");
            }
        }

        private void appendLine(String time, String line) {
            if (first == null || time.compareTo(first) < 0) first = time;
            if (last == null || time.compareTo(last) > 0) last = time;
            contents.append(line).append('\n');
        }

        String timeRange() { return first == null ? AppBuildInfo.UNKNOWN : first + " — " + last; }
    }

    private File file(int generation) {
        return new File(directory, generation == 0 ? "external-vnc.log" : "external-vnc." + generation + ".log");
    }

    private void rotate() throws IOException {
        boolean evicting = file(1).isFile() && file(2).isFile();
        for (int generation = 1; generation >= 0; generation--) {
            File source = file(generation);
            if (source.exists()) {
                Files.move(source.toPath(), file(generation + 1).toPath(), StandardCopyOption.REPLACE_EXISTING);
            }
        }
        rotations++;
        if (evicting) evictedSegments++;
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
