import io.github.externalvnc.common.AuthMode;
import io.github.externalvnc.common.BusinessException;
import io.github.externalvnc.common.ConnectionMode;
import io.github.externalvnc.common.ConnectionProfile;
import io.github.externalvnc.common.EncodingMode;
import io.github.externalvnc.common.FramePipelineProgress;
import io.github.externalvnc.common.FrameRegion;
import io.github.externalvnc.common.QualityMode;
import io.github.externalvnc.common.QualitySettings;
import io.github.externalvnc.common.SessionMetrics;
import io.github.externalvnc.common.ViewerSettings;
import io.github.externalvnc.domain.RemoteSession;
import io.github.externalvnc.domain.SavedPasswords;
import io.github.externalvnc.domain.SavedProfiles;
import io.github.externalvnc.domain.ViewerPreferences;
import io.github.externalvnc.repo.PasswordStore;
import io.github.externalvnc.repo.ProfileStore;
import io.github.externalvnc.repo.ViewerSettingsStore;
import io.github.externalvnc.repo.manager.rfb.RfbClient;
import io.github.externalvnc.service.SessionService;
import java.lang.management.ManagementFactory;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Phaser;
import java.util.concurrent.Executor;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

/** Real session and transport feeding a JVM pixel surface from the serialized output executor. */
final class LoopbackViewer implements RfbLoopbackBenchmark.Viewer {
    private static final java.lang.invoke.VarHandle REGION_OFFSET = regionField("offset");
    private static final java.lang.invoke.VarHandle REGION_STRIDE = regionField("stride");

    private static java.lang.invoke.VarHandle regionField(String name) {
        try {
            return java.lang.invoke.MethodHandles.publicLookup().findVarHandle(FrameRegion.class, name, int.class);
        } catch (NoSuchFieldException baseline) {
            return null;
        } catch (IllegalAccessException error) {
            throw new ExceptionInInitializerError(error);
        }
    }
    private final ExecutorService ui = Executors.newSingleThreadExecutor();
    private final SessionService service;
    private final Phaser activeReaders = new Phaser(1);
    private final long applyDelayNs;
    private int[] image;
    private volatile java.util.function.IntConsumer drawObserver;
    private long binding;
    private Measurement measurement;
    private volatile SessionMetrics transportMetrics;
    private final java.util.concurrent.atomic.AtomicInteger recoveryAttempts = new java.util.concurrent.atomic.AtomicInteger();

    static final class Measurement {
        private long startedAt = System.nanoTime(), firstApply, lastApply, lastDecodedAt;
        private final List<Long> times = new ArrayList<>();
        private final List<Long> dispatchTimes = new ArrayList<>();
        private long bytes;
        private int fullCopies;
        private final Gc startGc = Gc.sample();
        private Gc endGc;
        private SessionMetrics.Performance before, after, control;
        private long beforeWire, afterWire, stoppedAt;

        private void add(SessionService.Frame frame, long applyNs) {
            if (frame.pixels != null) {
                fullCopies++;
                bytes += (long) Integer.BYTES * frame.pixels.length;
            } else {
                for (var region : frame.regions) bytes += (long) Integer.BYTES * region.width * region.height;
            }
            times.add(applyNs);
            lastApply = System.nanoTime();
            lastDecodedAt = frame.decodedAtNs;
            if (firstApply == 0) firstApply = lastApply;
        }

        String csv(long finalPacketNs) {
            double elapsed = (finalPacketNs - startedAt) / 1e9;
            int frames = times.size();
            double activeFps = frames < 2 ? 0 : (frames - 1) * 1e9 / (lastApply - firstApply);
            long p95 = p95(times);
            double tailMs = Math.max(0, lastApply - finalPacketNs) / 1e6;
            return String.format(java.util.Locale.ROOT, "%.3f,%d,%.3f,%d,%d,%.3f,%.3f",
                    elapsed, frames, activeFps, fullCopies, bytes, p95 / 1e6, tailMs);
        }

        double finalDecodeToApplyMs() { return lastDecodedAt <= 0 ? -1 : (lastApply - lastDecodedAt) / 1e6; }

        String pipelineCsv() {
            // The counter snapshots share the same rolling ring only while the entire trial fits in it.
            boolean paired = stoppedAt - startedAt < java.util.concurrent.TimeUnit.SECONDS.toNanos(16);
            long allocationCount = paired ? after.pixels().arrayAllocations() - before.pixels().arrayAllocations() : -1;
            long allocated = paired ? after.pixels().allocatedBytes() - before.pixels().allocatedBytes() : -1;
            long updates = paired ? after.protocolUpdates() - before.protocolUpdates() : -1;
            long written = paired ? after.pixels().writtenPixels() - before.pixels().writtenPixels() : -1;
            long copied = paired ? after.copyBytes() - before.copyBytes() : -1;
            return String.format(java.util.Locale.ROOT, "%d,%d,%d,%d,%d,%d,%d,%d,%d,%d,%d,%d,%d,%d,%d",
                    allocationCount, allocated, updates, written, copied, afterWire - beforeWire,
                    control.elapsedNs(), control.planP95Ms(), control.captureWaitP95Ms(), control.captureHeldP95Ms(),
                    control.readerHeldP95Ms(), control.decodeP95Ms(), control.decodeP99Ms(),
                    control.decodeToDrawP95Ms(), endGc.collections() - startGc.collections());
        }

        private static long p95(List<Long> durations) {
            durations.sort(Long::compare);
            return durations.isEmpty() ? -1 : durations.get((int) Math.ceil(durations.size() * .95) - 1);
        }
    }

    private record Gc(long collections, long pauseMillis) {
        static Gc sample() {
            long collections = 0, millis = 0;
            for (var collector : ManagementFactory.getGarbageCollectorMXBeans()) {
                collections += Math.max(0, collector.getCollectionCount());
                millis += Math.max(0, collector.getCollectionTime());
            }
            return new Gc(collections, millis);
        }
    }

    LoopbackViewer(String host, int port, int fps, Executor reader,
                   Runnable onFrame, Consumer<BusinessException> failure) throws Exception {
        this(host, port, new QualitySettings(QualityMode.AUTO, fps, 0, QualitySettings.Color.RGB565, false),
                reader, onFrame, failure);
    }

    LoopbackViewer(String host, int port, QualitySettings quality, Executor reader,
                   Runnable onFrame, Consumer<BusinessException> failure) throws Exception {
        this(host, port, quality, reader, onFrame, failure, 0);
    }

    LoopbackViewer(String host, int port, QualitySettings quality, Executor reader,
                   Runnable onFrame, Consumer<BusinessException> failure, long applyDelayNs) throws Exception {
        this(host, port, quality, reader, onFrame, failure, applyDelayNs, EncodingMode.AUTO);
    }

    LoopbackViewer(String host, int port, QualitySettings quality, Executor reader, Runnable onFrame,
                   Consumer<BusinessException> failure, long applyDelayNs, EncodingMode encoding) throws Exception {
        this.applyDelayNs = applyDelayNs;
        var profile = new ConnectionProfile("bench", "bench", host, port, "", AuthMode.AUTO,
                ConnectionMode.DIRECT, 0, 0);
        var profiles = new SavedProfiles(new ProfileStore() {
            @Override public List<ConnectionProfile> list() { return List.of(profile); }
            @Override public ConnectionProfile find(String id) { return profile; }
            @Override public String defaultId() { return profile.id; }
            @Override public void upsert(ConnectionProfile value) { }
            @Override public void makeDefault(String id) { }
            @Override public void remove(String id) { }
        });
        var passwords = new SavedPasswords(new PasswordStore() {
            @Override public boolean hasSavedPassword(String id) { return false; }
            @Override public String load(String id) { return null; }
            @Override public void save(String id, String password) { }
            @Override public void remove(String id) { }
        });
        var preferences = new ViewerPreferences(new ViewerSettingsStore() {
            @Override public ViewerSettings read(ViewerSettings defaults) {
                return defaults.withQuality(quality).withEncodingMode(encoding);
            }
            @Override public void save(ViewerSettings settings) { }
        });
        var remote = new RemoteSession((p, username, password, auth, events) -> {
            transportMetrics = events.metrics();
            return new RfbClient(p.host, p.port, username, password, auth, events);
        });
        Executor trackedReader = task -> {
            activeReaders.register();
            reader.execute(() -> {
                try {
                    task.run();
                } finally {
                    activeReaders.arriveAndDeregister();
                }
            });
        };
        Executor trackedUi = task -> {
            long queuedAt = System.nanoTime();
            ui.execute(() -> {
                if (measurement != null) measurement.dispatchTimes.add(System.nanoTime() - queuedAt);
                task.run();
            });
        };
        service = new SessionService(remote, profiles, passwords, preferences, trackedReader, trackedUi,
                (level, category, message) -> {
                    if (category.equals("FRAME_RECOVERY") && message.contains(" attempt="))
                        recoveryAttempts.incrementAndGet();
                    if (category.equals("FRAME_PERFORMANCE") && Boolean.getBoolean("externalvnc.benchmark.pixelStats"))
                        System.err.println(message);
                }, failure);
        ui.submit(() -> {
            service.attach(new SessionService.Observer() {
                @Override public void onState(SessionService.State state) { }
                @Override public void onCursor(int x, int y) { }
                @Override public void onDisplaysChanged() { }
                @Override public void onFrame(SessionService.Frame frame) {
                    long started = System.nanoTime();
                    if (LoopbackViewer.this.applyDelayNs > 0) {
                        java.util.concurrent.locks.LockSupport.parkNanos(LoopbackViewer.this.applyDelayNs);
                    }
                    apply(frame);
                    long elapsed = System.nanoTime() - started;
                    if (measurement != null) measurement.add(frame, elapsed);
                    service.frameApplied(frame, elapsed);
                    service.frameDrawn(frame.epoch, frame.generation, frame.sequence, -1, frame.decodedAtNs);
                    service.focus(true);
                    var observer = drawObserver;
                    if (observer != null) observer.accept(image[0]);
                    onFrame.run();
                }
            });
            service.start(profile.id, null);
            service.setOutputState(FramePipelineProgress.OutputType.PAD, ++binding, true, false);
        }).get(4, TimeUnit.SECONDS);
    }

    private void apply(SessionService.Frame frame) {
        if (image == null || image.length != frame.width * frame.height) image = new int[frame.width * frame.height];
        if (frame.pixels != null) {
            System.arraycopy(frame.pixels, 0, image, 0, image.length);
            return;
        }
        for (var region : frame.regions) {
            int offset = REGION_OFFSET == null ? 0 : (int) REGION_OFFSET.get(region);
            int stride = REGION_STRIDE == null ? region.width : (int) REGION_STRIDE.get(region);
            for (int row = 0; row < region.height; row++) {
                System.arraycopy(region.argb, offset + row * stride, image,
                        (region.y + row) * frame.width + region.x, region.width);
            }
        }
    }

    void startMeasurement() throws Exception {
        ui.submit(() -> {
            measurement = new Measurement();
            measurement.before = transportMetrics.timings().snapshot(false);
            measurement.beforeWire = transportMetrics.totalRfbRxBytes();
            StageTiming.begin();
        }).get(4, TimeUnit.SECONDS);
    }

    Measurement stopMeasurement() throws Exception {
        return ui.submit(() -> {
            Measurement result = measurement;
            result.endGc = Gc.sample();
            result.after = transportMetrics.timings().snapshot(false);
            result.control = transportMetrics.timings().snapshot(true);
            result.afterWire = transportMetrics.totalRfbRxBytes();
            result.stoppedAt = System.nanoTime();
            StageTiming.end();
            measurement = null;
            return result;
        }).get(4, TimeUnit.SECONDS);
    }

    void reportTelemetry(Measurement sampled) throws Exception {
        String report = ui.submit(() -> {
            var status = service.transportStatus();
            var rates = status.sample();
            var performance = service.framePerformance();
            if (performance == null) return "No periodic frame sample before trace completion";
            var timing = performance.stages();
            return String.format(java.util.Locale.ROOT,
                    "receiveFps=%.2f applyFps=%.2f drawFps=%.2f presentationCap=%d requestTarget=%d"
                    + " requests=%d sampleSec=%.3f decodeP95Ms=%d applyP95Ms=%d drawP95Ms=%d"
                    + " uiDispatchP95Ms=%.3f copyBytes=%d fullCopies=%d mbPerMin=%.4f inputQueueP95Ms=%d"
                    + " decodeToDrawP95Ms=%d recoveries=%d reconnects=%d applyWorkMs=%.3f wireBytes=%d"
                    + " gcCollections=%d gcTimeMs=%d heapLiveBytes=%d heapLimitBytes=%d",
                    rates.receiveFps(), rates.applyFps(), rates.drawFps(), service.presentationLimit(),
                    service.requestFps(), rates.requests(), rates.elapsedNs() / 1e9,
                    timing.decodeP95Ms(), rates.applyP95Ms(), timing.drawP95Ms(),
                    Measurement.p95(sampled.dispatchTimes) / 1e6, timing.copyBytes(), timing.fullCopies(),
                    status.traffic().estimatedMbPerMin(), rates.inputWaitP95Ms(), timing.decodeToDrawP95Ms(),
                    recoveryAttempts.get(), status.epoch() - 1,
                    sampled.times.stream().mapToLong(Long::longValue).sum() / 1e6, status.traffic().sessionTotalBytes(),
                    sampled.endGc.collections() - sampled.startGc.collections(),
                    sampled.endGc.pauseMillis() - sampled.startGc.pauseMillis(),
                    performance.liveHeapBytes(), performance.heapBudgetBytes());
        }).get(4, TimeUnit.SECONDS);
        System.err.println(report);
    }

    int presentationLimit() throws Exception {
        return ui.submit(service::presentationLimit).get(4, TimeUnit.SECONDS);
    }

    int pixel(int index) throws Exception {
        return ui.submit(() -> image == null ? 0 : image[index]).get(4, TimeUnit.SECONDS);
    }

    long checksum() throws Exception {
        return ui.submit(() -> {
            var crc = new java.util.zip.CRC32();
            for (int pixel : image) {
                crc.update(pixel >>> 24);
                crc.update(pixel >>> 16);
                crc.update(pixel >>> 8);
                crc.update(pixel);
            }
            return crc.getValue();
        }).get(4, TimeUnit.SECONDS);
    }

    void blockOutputFor(long millis) {
        ui.execute(() -> {
            try {
                TimeUnit.MILLISECONDS.sleep(millis);
            } catch (InterruptedException stopped) {
                Thread.currentThread().interrupt();
            }
        });
    }

    void observeFirstPixel(java.util.function.IntConsumer observer) { drawObserver = observer; }

    @Override public void scroll(int steps) throws Exception {
        ui.submit(() -> service.scrollSteps(true, steps)).get(4, TimeUnit.SECONDS);
    }

    @Override public void move(int x, int y) throws Exception {
        ui.submit(() -> service.move(x, y)).get(4, TimeUnit.SECONDS);
    }

    @Override public boolean key(int symbol, boolean down) throws Exception {
        return ui.submit(() -> service.key(symbol, down)).get(4, TimeUnit.SECONDS);
    }

    @Override public void refreshAndSwitchOutput() throws Exception {
        ui.submit(() -> {
            FramePipelineProgress.OutputType type = ++binding % 2 == 0
                    ? FramePipelineProgress.OutputType.HDMI : FramePipelineProgress.OutputType.PAD;
            service.setOutputState(type, binding, true, false);
            if (!service.refreshAndRebuild()) throw new IllegalStateException("Refresh rejected on active viewer");
        }).get(4, TimeUnit.SECONDS);
    }

    public static void main(String[] args) throws Exception {
        RfbLoopbackBenchmark.run(args, LoopbackViewer::new);
    }

    @Override public void close() throws Exception {
        try {
            ui.submit(service::disconnect).get(4, TimeUnit.SECONDS);
            activeReaders.awaitAdvanceInterruptibly(activeReaders.arrive(), 4, TimeUnit.SECONDS);
        } finally {
            ui.shutdown();
            if (!ui.awaitTermination(4, TimeUnit.SECONDS)) throw new IllegalStateException("UI executor leaked");
        }
    }
}
