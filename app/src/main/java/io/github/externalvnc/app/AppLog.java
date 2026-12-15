package io.github.externalvnc.app;

import io.github.externalvnc.app.DiagnosticArchive.CaptureStatus;
import io.github.externalvnc.common.BusinessException;
import io.github.externalvnc.common.DiagnosticContext;
import io.github.externalvnc.common.LogLevel;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeFormatterBuilder;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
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
import java.util.function.Consumer;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** File storage for app-private, size-capped diagnostics. */
public final class AppLog {
    public enum Scope { CURRENT_RUN, CURRENT_SESSION, ALL_HISTORY, PERFORMANCE_CAPTURE, CURRENT_AND_PREVIOUS_RUN }

    public record Selection(Scope scope, DiagnosticContext context) { }

    private static final int PERFORMANCE_SEGMENT_BYTES = 512 * 1024;
    private static final int SESSION_SEGMENT_BYTES = 256 * 1024;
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

    private final DiagnosticRetention performance, sessions, inputs;
    private final PerformanceCapture capture = new PerformanceCapture(System::nanoTime);
    private final Consumer<IOException> writeFailure;
    private final AppBuildInfo build;
    private final Instant runStarted = Instant.now();
    private final String runId = UUID.randomUUID().toString();
    private final String buildFields;
    private final Map<Long, SessionTimes> sessionTimes = new LinkedHashMap<>();
    private long latestSession, clearCount;
    private final Semaphore ordinarySlots = new Semaphore(ORDINARY_TASK_LIMIT);
    private final ThreadPoolExecutor worker = new ThreadPoolExecutor(1, 1, 0, TimeUnit.SECONDS,
            new ArrayBlockingQueue<>(ORDINARY_TASK_LIMIT + 32), task -> {
                Thread thread = new Thread(task, "app-diagnostics");
                thread.setDaemon(true);
                return thread;
            });
    private volatile LogLevel level;
    private volatile long archiveDebugUntilNs;

    AppLog(File directory, LogLevel level, AppBuildInfo build, Consumer<IOException> writeFailure) {
        performance = new DiagnosticRetention(directory, "external-vnc", PERFORMANCE_SEGMENT_BYTES);
        sessions = new DiagnosticRetention(directory, "external-vnc-session", SESSION_SEGMENT_BYTES);
        inputs = new DiagnosticRetention(directory, "external-vnc-input", SESSION_SEGMENT_BYTES);
        this.level = level;
        this.build = build;
        this.writeFailure = writeFailure;
        buildFields = "version=" + build.versionName() + " versionCode=" + build.versionCode()
                + " buildSha=" + build.commitSha() + " buildTime=" + build.buildTime()
                + " buildType=" + build.buildType() + " worktree=" + build.worktree();
    }

    public String runId() { return runId; }

    public LogLevel level() { return level; }

    boolean includes(LogLevel eventLevel) {
        long until = archiveDebugUntilNs;
        return level.includes(eventLevel) || until != 0 && System.nanoTime() - until < 0;
    }

    void setLevel(LogLevel level) { this.level = level; }

    public void log(LogLevel eventLevel, String category, String message) {
        log(eventLevel, category, DiagnosticContext.APP, false, message);
    }

    public void log(LogLevel eventLevel, String category, DiagnosticContext context,
                    boolean essential, String message) {
        boolean lifecycle = essential || sessionEvent(eventLevel, category);
        DiagnosticRetention channel = lifecycle ? sessions : "INPUT_ACTIVITY".equals(category) ? inputs : performance;
        if (!lifecycle && !includes(eventLevel)) return;
        if (!lifecycle && !ordinarySlots.tryAcquire()) {
            channel.drop();
            return;
        }
        Instant time = Instant.now();
        try {
            worker.execute(() -> {
                try {
                    write(channel, time, eventLevel, category, context, message);
                } finally {
                    if (!lifecycle) ordinarySlots.release();
                }
            });
        } catch (RejectedExecutionException full) {
            if (!lifecycle) ordinarySlots.release();
            channel.drop();
            if (lifecycle) writeFailure.accept(new IOException("Diagnostic queue is full", full));
        }
    }

    private static boolean sessionEvent(LogLevel level, String category) {
        if (level == LogLevel.DEBUG) return false;
        return switch (category) {
            case "CONNECT", "DISPLAY", "DISPLAY_SCOPE", "FRAME_RECOVERY", "TRANSPORT_LIVENESS", "NATIVE_SOAK",
                    "CRASH", "SESSION_VISIBILITY", "RESOLUTION", "CODEC", "MVS" -> true;
            case "RFB", "INPUT_QUEUE" -> LogLevel.WARN.includes(level);
            default -> false;
        };
    }

    void crash(Throwable error) {
        write(sessions, Instant.now(), LogLevel.ERROR, "CRASH", DiagnosticContext.APP,
                safeFailure(new BusinessException(BusinessException.Code.INTERNAL_ERROR, error)));
    }

    private void write(DiagnosticRetention channel, Instant time, LogLevel level, String category,
                       DiagnosticContext context, String message) {
        try {
            append(channel, time, level, category, context, message);
        } catch (IOException error) {
            channel.drop();
            writeFailure.accept(error);
        }
    }

    private synchronized void append(DiagnosticRetention channel, Instant time, LogLevel level, String category,
                                     DiagnosticContext context, String message) throws IOException {
        if ("CONNECT".equals(category)) recordSessionTimes(context, message, time);
        String line = TIME.format(time) + " [" + level + "] [" + category + "] @v1 " + buildFields
                + " runId=" + runId + " session=" + context.sessionId() + " epoch=" + context.epoch()
                + " generation=" + context.frameGeneration() + " | " + redact(message) + "\n";
        byte[] encoded = line.getBytes(StandardCharsets.UTF_8);
        capture.record(category, context, encoded);
        channel.append(encoded);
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

    /** Start a session-scoped, bounded diagnostic capture on the existing ordered writer. */
    public void startPerformanceCapture(int seconds, DiagnosticContext context, String environment,
                                        CaptureScene scene) throws IOException {
        awaitOrdered(() -> {
            archiveDebugUntilNs = 0;
            capture.start(seconds, context.sessionId(), redact(environment), Instant.now(), droppedDiagnostics());
            capture.markScene(context.sessionId(), scene);
            return null;
        });
    }

    public boolean markPerformanceScene(DiagnosticContext context, CaptureScene scene) throws IOException {
        return awaitOrdered(() -> capture.markScene(context.sessionId(), scene));
    }

    public String performanceCaptureStatus(boolean stop) throws IOException {
        return awaitOrdered(() -> {
            if (stop) archiveDebugUntilNs = 0;
            return capture.status(stop, droppedDiagnostics());
        });
    }

    public record ArchiveRequest(long token, long waitNs) { }

    /** Ordinary logs and capture are both taken on the same ordered writer. */
    public ArchiveRequest prepareArchive(DiagnosticContext context, String environment) throws IOException {
        return awaitOrdered(() -> {
            long session = context.sessionId() > 0 ? context.sessionId() : latestSession;
            var window = capture.archiveWindow(session);
            if (window == null) {
                if (context.sessionId() <= 0) return new ArchiveRequest(0, 0);
                capture.start(60, session, redact(environment), Instant.now(), droppedDiagnostics());
                long wait = TimeUnit.SECONDS.toNanos(60);
                archiveDebugUntilNs = System.nanoTime() + wait;
                window = capture.archiveWindow(session);
            }
            if (window == null) throw new IOException("No sampling window");
            return new ArchiveRequest(window.serial(), window.delayNs());
        });
    }

    public DiagnosticArchive archive(ArchiveRequest request) throws IOException {
        return awaitOrdered(() -> {
            CaptureStatus status = request.token() == 0 ? CaptureStatus.NO_CURRENT_SESSION : capture.archiveStatus(request.token());
            Instant now = Instant.now();
            var scope = status == CaptureStatus.NO_CURRENT_SESSION ? Scope.CURRENT_AND_PREVIOUS_RUN : Scope.CURRENT_RUN;
            var selection = new Selection(scope, DiagnosticContext.APP);
            append(sessions, now, LogLevel.INFO, "LOG", DiagnosticContext.APP,
                    "event=EXPORT scope=DIAGNOSTIC_ZIP capture=" + status + " ordinary=" + scope);
            String sampled = status == CaptureStatus.AVAILABLE
                    ? build.diagnosticSummary() + "\nRun ID: " + runId + "\n" + capture.export(false, droppedDiagnostics())
                    : null;
            return new DiagnosticArchive(archiveName(now), sampled, readRetained(selection, now), status);
        });
    }

    private String archiveName(Instant now) {
        String stamp = FILE_TIME.format(now.atZone(ZoneId.systemDefault()));
        return "external-vnc-v" + safeFilePart(build.versionName()) + "-" + safeFilePart(build.shortCommit())
                + "-" + stamp + "-" + UUID.randomUUID().toString().substring(0, 8) + ".zip";
    }

    private static String safeFilePart(String value) { return value.replaceAll("[^a-zA-Z0-9._-]", "_"); }

    private long droppedDiagnostics() {
        return (long) performance.dropped() + sessions.dropped() + inputs.dropped();
    }

    /** Call from I/O work. The ordered writer creates the snapshot without doing any document I/O. */
    public String snapshot(Selection selection, boolean exporting) throws IOException {
        return awaitOrdered(() -> {
            Instant time = Instant.now();
            if (selection.scope() == Scope.PERFORMANCE_CAPTURE)
                return build.diagnosticSummary() + "\nRun ID: " + runId + "\n"
                        + capture.export(exporting, droppedDiagnostics());
            if (exporting) {
                append(sessions, time, LogLevel.INFO, "LOG", selection.context(),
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
        archiveDebugUntilNs = 0;
        capture.clear();
        performance.clear();
        sessions.clear();
        inputs.clear();
        clearCount++;
        append(sessions, Instant.now(), LogLevel.INFO, "LOG", DiagnosticContext.APP, "event=LOGS_CLEARED");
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
        String previous = selection.scope() == Scope.CURRENT_AND_PREVIOUS_RUN ? previousRun() : null;
        Snapshot snapshot = new Snapshot(selection, previous);
        performance.read(line -> snapshot.add(line, snapshot.performanceRange));
        sessions.read(line -> snapshot.add(line, snapshot.sessionRange));
        inputs.read(line -> snapshot.add(line, snapshot.inputRange));
        String contents = snapshot.contents();
        if (exportedAt == null) return contents;
        return build.diagnosticSummary()
                + "\nExport Scope: " + selection.scope() + "\nExport Time: " + TIME.format(exportedAt)
                + "\nRun ID: " + runId + "\nApp Run Start: " + TIME.format(runStarted)
                + snapshot.previousRunHeader()
                + "\nLog Time Range: " + snapshot.range + sessionSummary(selection)
                + channelSummary("Performance", snapshot.performanceRange, performance)
                + channelSummary("Session Events", snapshot.sessionRange, sessions)
                + channelSummary("Input Activity", snapshot.inputRange, inputs)
                + "\nRun Start Record Retained In Export: " + snapshot.runStartRetained
                + "\nRotations This Run: " + (performance.rotations() + sessions.rotations() + inputs.rotations())
                + "\nEvicted Segments This Run: " + (performance.evicted() + sessions.evicted() + inputs.evicted())
                + "\nClears This Run: " + clearCount
                + "\nMixed Builds: " + (snapshot.builds.size() > 1)
                + "\nLegacy Records: " + snapshot.legacy
                + "\nDropped This Run: " + (performance.dropped() + sessions.dropped() + inputs.dropped())
                + "\n\n" + contents;
    }

    private String previousRun() throws IOException {
        var previous = new PriorRun(runId);
        performance.read(previous::observe);
        sessions.read(previous::observe);
        inputs.read(previous::observe);
        return previous.id;
    }

    /** A restart includes one identifiable retained run, never the entire historical store. */
    private static final class PriorRun {
        private final String current;
        private String id, timestamp = "";

        PriorRun(String current) { this.current = current; }

        void observe(String line) {
            Matcher entry = IDENTIFIED_LINE.matcher(line);
            if (!entry.matches() || current.equals(entry.group(4))) return;
            String observed = entry.group(1);
            if (observed.compareTo(timestamp) < 0) return;
            id = entry.group(4);
            timestamp = observed;
        }
    }

    private static String channelSummary(String name, TimeRange range, DiagnosticRetention retention) {
        return "\n" + name + " Time Range: " + range
                + "\n" + name + " Rotations This Run: " + retention.rotations()
                + "\n" + name + " Evicted Segments This Run: " + retention.evicted()
                + "\n" + name + " Dropped This Run: " + retention.dropped();
    }

    private record Entry(String time, String line) { }

    private static final class TimeRange {
        private String first, last;

        void include(String timestamp) {
            if (first == null || timestamp.compareTo(first) < 0) first = timestamp;
            if (last == null || timestamp.compareTo(last) > 0) last = timestamp;
        }

        @Override public String toString() { return first == null ? AppBuildInfo.UNKNOWN : first + " — " + last; }
    }

    private final class Snapshot {
        private final Selection selection;
        private final String previous;
        private final List<Entry> entries = new ArrayList<>();
        private final Set<String> builds = new HashSet<>();
        private final TimeRange range = new TimeRange();
        private final TimeRange performanceRange = new TimeRange(), sessionRange = new TimeRange();
        private final TimeRange inputRange = new TimeRange();
        private boolean legacy, runStartRetained;

        Snapshot(Selection selection, String previous) {
            this.selection = selection;
            this.previous = previous;
        }

        String previousRunHeader() {
            if (selection.scope() != Scope.CURRENT_AND_PREVIOUS_RUN) return "";
            return "\nPrevious Retained Run ID: " + (previous == null ? "NONE" : previous);
        }

        private boolean includes(Matcher entry) {
            return switch (selection.scope()) {
                case CURRENT_RUN -> runId.equals(entry.group(4));
                case CURRENT_AND_PREVIOUS_RUN -> runId.equals(entry.group(4)) || entry.group(4).equals(previous);
                case CURRENT_SESSION -> runId.equals(entry.group(4)) && selection.context().sessionId() > 0
                        && Long.toString(selection.context().sessionId()).equals(entry.group(5));
                case ALL_HISTORY -> true;
                case PERFORMANCE_CAPTURE -> false;
            };
        }

        void add(String line, TimeRange channel) {
            Matcher identified = IDENTIFIED_LINE.matcher(line);
            if (identified.matches()) {
                if (includes(identified)) {
                    builds.add(identified.group(3));
                    if (runId.equals(identified.group(4)) && line.contains(" | event=APP_START"))
                        runStartRetained = true;
                    appendLine(identified.group(1), line, channel);
                }
            } else if (selection.scope() == Scope.ALL_HISTORY) {
                addLegacy(line, channel);
            }
        }

        private void addLegacy(String line, TimeRange channel) {
            if (CURRENT_LINE.matcher(line).matches()) {
                legacy = true;
                appendLine(line.substring(0, 24), "[LEGACY] " + redact(line), channel);
                return;
            }
            Matcher old = LEGACY_LINE.matcher(line);
            if (old.matches()) {
                legacy = true;
                appendLine(old.group(1), "[LEGACY] " + old.group(1) + " [" + old.group(2)
                        + "] （旧版日志详情已隐藏）", channel);
            }
        }

        private void appendLine(String time, String line, TimeRange channel) {
            range.include(time);
            channel.include(time);
            entries.add(new Entry(time, line));
        }

        String contents() {
            entries.sort(Comparator.comparing(Entry::time));
            var contents = new StringBuilder();
            for (Entry entry : entries) contents.append(entry.line()).append('\n');
            return contents.toString();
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
