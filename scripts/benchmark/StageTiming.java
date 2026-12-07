import java.util.Arrays;
import java.util.Locale;

/** Test-only distributions from a single measured replay. */
public final class StageTiming {
    private enum Stage {
        PLAN, CAPTURE_WAIT, CAPTURE_HELD, READER_WAIT, READER_HELD, DECODE, PAYLOAD,
        COPY, UI_QUEUE, APPLY, DRAW, DECODE_TO_DRAW, CAPTURE_START, CAPTURE_DURATION, INTERVAL, INPUT_WAIT, INPUT_WRITE
    }

    private static final boolean ENABLED = Boolean.getBoolean("externalvnc.benchmark.stageTiming");
    private static final Stage[] STAGES = Stage.values();
    private static final long[][] VALUES = new long[STAGES.length][8192];
    private static final int[] SIZES = new int[STAGES.length];
    private static long startedAt;
    private static boolean measuring;
    private static int omitted;

    private StageTiming() { }

    static synchronized void begin() {
        if (!ENABLED) return;
        Arrays.fill(SIZES, 0);
        omitted = 0;
        startedAt = System.nanoTime();
        measuring = true;
    }

    static synchronized void end() {
        if (!ENABLED) return;
        long duration = System.nanoTime() - startedAt;
        measuring = false;
        for (Stage stage : STAGES) {
            int i = stage.ordinal();
            int size = SIZES[i];
            if (size == 0) continue;
            Arrays.sort(VALUES[i], 0, size);
            System.err.printf(Locale.ROOT,
                    "REPLAY_STAGE stage=%s durationNs=%d samples=%d p50Us=%.1f p95Us=%.1f p99Us=%.1f maxUs=%.1f omitted=%d%n",
                    stage, duration, size, percentile(i, size, 50), percentile(i, size, 95),
                    percentile(i, size, 99), percentile(i, size, 100), omitted);
        }
        if (omitted != 0) throw new IllegalStateException("Replay exceeded the stage sample capacity");
    }

    private static double percentile(int stage, int count, int pct) {
        return VALUES[stage][(count * pct + 99) / 100 - 1] / 1000.0;
    }

    private static synchronized void add(Stage stage, long nanos) {
        if (!measuring || nanos < 0) return;
        int index = stage.ordinal();
        if (SIZES[index] == VALUES[index].length) {
            omitted++;
            return;
        }
        VALUES[index][SIZES[index]++] = nanos;
    }

    public static void stage(Object stage, long nanos) {
        switch (((Enum<?>) stage).name()) {
            case "PIXEL_PLAN" -> plan(nanos);
            case "UI_QUEUE" -> add(Stage.UI_QUEUE, nanos);
            case "DRAW" -> add(Stage.DRAW, nanos);
            case "DECODE_TO_DRAW" -> add(Stage.DECODE_TO_DRAW, nanos);
            default -> { }
        }
    }

    public static void plan(long nanos) { add(Stage.PLAN, nanos); }

    public static void lock(long wait, long held, boolean reader) {
        add(reader ? Stage.READER_WAIT : Stage.CAPTURE_WAIT, wait);
        add(reader ? Stage.READER_HELD : Stage.CAPTURE_HELD, held);
    }

    public static void timeout(long wait, long held) { lock(wait, held, false); }
    public static void legacyTimeout(long wait) { timeout(wait, -1); }

    public static void decoded(long payload, long decode) {
        add(Stage.PAYLOAD, payload);
        add(Stage.DECODE, decode);
    }

    public static void copy(long nanos) { add(Stage.COPY, nanos); }
    public static void apply(long nanos) { add(Stage.APPLY, nanos); }
    public static void inputStarted(long nanos) { add(Stage.INPUT_WAIT, nanos); }
    public static void inputSent(long nanos) { add(Stage.INPUT_WRITE, nanos); }

    public static void presentation(long scheduling, long capture, long interval) {
        add(Stage.CAPTURE_START, scheduling);
        add(Stage.CAPTURE_DURATION, capture);
        add(Stage.INTERVAL, interval);
    }
}
