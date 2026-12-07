import io.github.externalvnc.common.AuthMode;
import io.github.externalvnc.common.BusinessException;
import io.github.externalvnc.common.DesktopEvents;
import io.github.externalvnc.common.LogLevel;
import io.github.externalvnc.repo.manager.rfb.RfbClient;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.lang.management.ManagementFactory;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicLongArray;
import java.util.concurrent.Executor;
import java.util.function.Consumer;
import java.util.concurrent.atomic.AtomicReference;

/** Controlled changing RAW desktop. Delay and rate limits apply to the mock peer's reply path. */
public final class RfbLoopbackBenchmark {
    private static final int WIDTH = 320, HEIGHT = 180, PATCH_W = 40, PATCH_H = 24, KEYS = 100;
    private static final int MEASUREMENT_MS = 4000;
    private final AtomicLong bytesToClient = new AtomicLong(), bytesFromClient = new AtomicLong();
    private final AtomicInteger frames = new AtomicInteger(), requests = new AtomicInteger(), full = new AtomicInteger();
    private final AtomicInteger keyUps = new AtomicInteger(), pointerMoves = new AtomicInteger();
    private final AtomicInteger pixelMessages = new AtomicInteger();
    private final AtomicInteger wheelSteps = new AtomicInteger();
    private int previousMessages, previousApplied;
    private long nextResourceSample;
    private final AtomicLongArray submitted;
    private final List<Long> keyDelays = Collections.synchronizedList(new ArrayList<>());
    private final CountDownLatch seed = new CountDownLatch(1);
    private final AtomicReference<Throwable> error = new AtomicReference<>();
    private volatile long start = Long.MAX_VALUE, end = Long.MAX_VALUE;
    private volatile boolean stopped;
    private final String profile;
    private final long durationMs;

    interface Viewer extends AutoCloseable {
        boolean key(int symbol, boolean down) throws Exception;
        void move(int x, int y) throws Exception;
        void scroll(int steps) throws Exception;
        void refreshAndSwitchOutput() throws Exception;
    }

    @FunctionalInterface interface ViewerFactory {
        Viewer create(String host, int port, int fps, Executor reader, Runnable onFrame,
                      Consumer<BusinessException> failure) throws Exception;
    }

    private RfbLoopbackBenchmark(String profile, long durationMs) {
        this.profile = profile;
        this.durationMs = durationMs;
        submitted = new AtomicLongArray(Math.max(KEYS, Math.toIntExact(durationMs / 6000)));
    }

    public static void main(String[] args) throws Exception { run(args, null); }

    static void run(String[] args, ViewerFactory viewer) throws Exception {
        int fps = Integer.parseInt(args[0]), delayMs = Integer.parseInt(args[1]), mbps = Integer.parseInt(args[2]);
        if (args.length == 3) {
            new RfbLoopbackBenchmark("dynamic", MEASUREMENT_MS).run(fps, delayMs, mbps);
            return;
        }
        String profile = args[3];
        long seconds = Long.parseLong(args[4]);
        int connections = Integer.parseInt(args[5]);
        if (!List.of("static", "dynamic", "mixed").contains(profile)
                || connections < 1 || seconds < connections) throw new IllegalArgumentException("Invalid soak profile");
        long before = System.nanoTime();
        for (int i = 0; i < connections; i++) {
            long duration = seconds / connections + (i < seconds % connections ? 1 : 0);
            var benchmark = new RfbLoopbackBenchmark(profile, Math.multiplyExact(1000, duration));
            if (viewer == null) benchmark.run(fps, delayMs, mbps);
            else benchmark.runViewer(fps, delayMs, mbps, viewer);
            logResources(i + 1);
        }
        System.out.printf("profile=%s elapsedSeconds=%d completedConnections=%d%n", profile,
                TimeUnit.NANOSECONDS.toSeconds(System.nanoTime() - before), connections);
    }

    private static void logResources(int connections) {
        long gc = ManagementFactory.getGarbageCollectorMXBeans().stream().mapToLong(b -> b.getCollectionCount()).sum();
        long gcMs = ManagementFactory.getGarbageCollectorMXBeans().stream().mapToLong(b -> b.getCollectionTime()).sum();
        long activeWriters = Thread.getAllStackTraces().keySet().stream()
                .filter(t -> t.isAlive() && t.getName().equals("rfb-outbound")).count();
        if (activeWriters != 0) throw new IllegalStateException("Writer remains alive after connection close");
        System.out.printf("connections=%d heapBytes=%d threads=%d gcCount=%d gcMs=%d outboundThreads=%d%n",
                connections, ManagementFactory.getMemoryMXBean().getHeapMemoryUsage().getUsed(),
                ManagementFactory.getThreadMXBean().getThreadCount(), gc, gcMs, activeWriters);
    }

    private void run(int fps, int delayMs, int mbps) throws Exception {
        var threads = Executors.newFixedThreadPool(4);
        try (var server = new ServerSocket(0, 1, InetAddress.getLoopbackAddress());
             var client = new RfbClient(InetAddress.getLoopbackAddress().getHostAddress(), server.getLocalPort(),
                     "", "", AuthMode.AUTO, new DesktopEvents() {
                @Override public void onConnected(String name, int width, int height) { }
                @Override public void onFrame(int width, int height, int[] pixels) {
                    seed.countDown();
                    if (measuring()) frames.incrementAndGet();
                }
                @Override public void onError(BusinessException problem) { error.compareAndSet(null, problem); }
                @Override public void onDisconnected() { }
                @Override public void onDiagnostic(LogLevel level, String message) { }
             })) {
            var peer = threads.submit(() -> {
                try (Socket socket = server.accept()) {
                    serve(socket, threads, delayMs, mbps);
                }
                return null;
            });
            client.setFastColor(true);
            client.setTargetFps(fps);
            var reader = threads.submit(client::runBlocking);
            if (!seed.await(8, TimeUnit.SECONDS)) throw new IllegalStateException("Seed timeout", error.get());
            Thread.sleep(1000);
            start = System.nanoTime();
            end = start + TimeUnit.MILLISECONDS.toNanos(durationMs);
            for (int i = 0; i < KEYS; i++) {
                long next = start + i * TimeUnit.MILLISECONDS.toNanos(durationMs / KEYS);
                TimeUnit.NANOSECONDS.sleep(Math.max(0, next - System.nanoTime()));
                submitted.set(i, System.nanoTime());
                client.sendKey(i + 32, true);
                client.sendKey(i + 32, false);
                if (profile.equals("mixed") && i % 20 == 0 && !client.requestFullRefresh()) {
                    throw new IllegalStateException("Refresh rejected on an active session");
                }
            }
            TimeUnit.NANOSECONDS.sleep(Math.max(0, end - System.nanoTime()));
            stopped = true;
            client.close();
            reader.get(4, TimeUnit.SECONDS);
            peer.get(4, TimeUnit.SECONDS);
            if (error.get() != null) throw new IllegalStateException("RFB peer failed", error.get());
            if (keyDelays.size() != KEYS) throw new IllegalStateException("Input delivery mismatch: " + keyDelays.size());
            if (!profile.equals("static") && frames.get() == 0) throw new IllegalStateException("No dynamic frames");
            Collections.sort(keyDelays);
            double p95 = keyDelays.isEmpty() ? -1 : keyDelays.get((keyDelays.size() * 95 + 99) / 100 - 1) / 1e6;
            System.out.printf(java.util.Locale.ROOT, "%d,%d,%d,%d,%d,%d,%d,%d,%d,%.3f%n",
                    fps, delayMs, mbps, frames.get(), requests.get(), full.get(), bytesToClient.get(),
                    bytesFromClient.get(), keyDelays.size(), p95);
        } finally {
            threads.shutdownNow();
            if (!threads.awaitTermination(4, TimeUnit.SECONDS)) throw new IllegalStateException("Peer threads leaked");
        }
    }

    record ViewerResult(int applied, int requests) { }

    static ViewerResult pacedSample(int fps, ViewerFactory viewer) throws Exception {
        var sample = new RfbLoopbackBenchmark("dynamic", MEASUREMENT_MS);
        sample.runViewer(fps, 0, 0, viewer);
        return new ViewerResult(sample.frames.get(), sample.requests.get());
    }

    private void runViewer(int fps, int delayMs, int mbps, ViewerFactory viewerFactory) throws Exception {
        int keys = profile.equals("static") ? 0 : submitted.length();
        var threads = Executors.newFixedThreadPool(4);
        try (var server = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
            var peer = threads.submit(() -> {
                try (Socket socket = server.accept()) {
                    serve(socket, threads, delayMs, mbps);
                }
                return null;
            });
            try (var viewer = viewerFactory.create(server.getInetAddress().getHostAddress(), server.getLocalPort(),
                    fps, threads, () -> {
                        seed.countDown();
                        if (measuring()) frames.incrementAndGet();
                    }, problem -> error.compareAndSet(null, problem))) {
                if (!seed.await(8, TimeUnit.SECONDS)) throw new IllegalStateException("Seed timeout", error.get());
                Thread.sleep(1000);
                start = System.nanoTime();
                end = start + TimeUnit.MILLISECONDS.toNanos(durationMs);
                nextResourceSample = start + TimeUnit.MINUTES.toNanos(1);
                for (int i = 0; i < keys; i++) {
                    long stepNs = TimeUnit.MILLISECONDS.toNanos(durationMs) / keys;
                    awaitViewerTime(start + i * stepNs);
                    submitted.set(i, System.nanoTime());
                    if (!viewer.key(i + 32, true) || !viewer.key(i + 32, false))
                        throw new IllegalStateException("Viewer rejected input during a trusted session");
                    if (profile.equals("mixed")) {
                        viewer.move(i * 3 % WIDTH, i * 7 % HEIGHT);
                        if (i % 20 == 0) viewer.refreshAndSwitchOutput();
                        else viewer.scroll(19);
                    }
                }
                awaitViewerTime(end);
                stopped = true;
            }
            peer.get(4, TimeUnit.SECONDS);
            if (error.get() != null) throw new IllegalStateException("RFB peer failed", error.get());
            if (keyDelays.size() != keys || keyUps.get() != keys)
                throw new IllegalStateException("Input delivery mismatch: downs=" + keyDelays.size() + " ups=" + keyUps.get());
            if (profile.equals("mixed") && (pointerMoves.get() == 0 || wheelSteps.get() == 0))
                throw new IllegalStateException("No pointer motion or scroll reached the peer");
            if (keys == 0 && (full.get() != 0 || frames.get() != 0))
                throw new IllegalStateException("Idle viewer requested or presented another full frame");
            if (!profile.equals("static") && frames.get() == 0) throw new IllegalStateException("No dynamic frames");
            Collections.sort(keyDelays);
            double p95 = keys == 0 ? -1 : keyDelays.get((keyDelays.size() * 95 + 99) / 100 - 1) / 1e6;
            System.out.printf(java.util.Locale.ROOT, "%d,%d,%d,%d,%d,%d,%d,%d,%d,%.3f%n",
                    fps, delayMs, mbps, frames.get(), requests.get(), full.get(), bytesToClient.get(),
                    bytesFromClient.get(), keyDelays.size(), p95);
            System.out.printf("verified keyUps=%d pointerMoves=%d wheelSteps=%d pixelUpdates=%d%n",
                    keyUps.get(), pointerMoves.get(), wheelSteps.get(), pixelMessages.get());
        } finally {
            threads.shutdownNow();
            if (!threads.awaitTermination(4, TimeUnit.SECONDS)) throw new IllegalStateException("Peer threads leaked");
        }
    }

    private void awaitViewerTime(long deadline) throws InterruptedException {
        long remaining;
        while ((remaining = deadline - System.nanoTime()) > 0) {
            TimeUnit.NANOSECONDS.sleep(Math.min(remaining, TimeUnit.SECONDS.toNanos(5)));
            int offered = pixelMessages.get(), applied = frames.get();
            if (offered - previousMessages > 3 && applied == previousApplied)
                throw new IllegalStateException("Screen stopped updating while new pixel messages arrived");
            previousMessages = offered;
            previousApplied = applied;
            long now = System.nanoTime();
            if (now >= nextResourceSample) {
                nextResourceSample += TimeUnit.MINUTES.toNanos(1);
                var heap = ManagementFactory.getMemoryMXBean().getHeapMemoryUsage();
                System.out.printf("soakSeconds=%d pixelUpdates=%d applied=%d heapUsed=%d heapMax=%d threads=%d%n",
                        TimeUnit.NANOSECONDS.toSeconds(now - start), offered, applied, heap.getUsed(), heap.getMax(),
                        ManagementFactory.getThreadMXBean().getThreadCount());
            }
        }
    }

    private void serve(Socket socket, ExecutorService threads, int delayMs, int mbps) throws Exception {
        socket.setTcpNoDelay(true);
        var in = new DataInputStream(socket.getInputStream());
        var out = new DataOutputStream(socket.getOutputStream());
        out.writeBytes("RFB 003.008\n");
        in.readFully(new byte[12]);
        out.writeShort(0x0101);
        if (in.readUnsignedByte() != 1) throw new IOException("Unexpected security type");
        out.writeInt(0);
        if (in.readUnsignedByte() != 1) throw new IOException("Expected shared session");
        out.writeShort(WIDTH); out.writeShort(HEIGHT); out.write(new byte[16]); out.writeInt(0);
        in.readFully(new byte[20]);
        if (in.readUnsignedByte() != 2) throw new IOException("Expected encodings");
        in.readUnsignedByte();
        in.readFully(new byte[in.readUnsignedShort() * 4]);

        var replies = new ArrayBlockingQueue<Boolean>(4);
        var writer = threads.submit(() -> writeFrames(out, replies, delayMs, mbps));
        try {
            for (int type; (type = in.read()) != -1;) {
                switch (type) {
                    case 3 -> {
                        boolean incremental = in.readBoolean();
                        in.readFully(new byte[8]);
                        if (measuring()) {
                            (incremental ? requests : full).incrementAndGet();
                            bytesFromClient.addAndGet(10);
                        }
                        if (!replies.offer(incremental)) throw new IOException("Too many outstanding requests");
                    }
                    case 4 -> {
                        boolean pressed = in.readBoolean();
                        in.readUnsignedShort();
                        int key = in.readInt() - 32;
                        if (measuring()) bytesFromClient.addAndGet(8);
                        if (key >= 0 && key < submitted.length()) {
                            if (pressed) keyDelays.add(System.nanoTime() - submitted.get(key));
                            else keyUps.incrementAndGet();
                        }
                    }
                    case 5 -> {
                        int buttons = in.readUnsignedByte();
                        in.skipNBytes(4);
                        if ((buttons & 24) != 0) wheelSteps.incrementAndGet();
                        pointerMoves.incrementAndGet();
                        if (measuring()) bytesFromClient.addAndGet(6);
                    }
                    default -> throw new IOException("Unexpected client message " + type);
                }
            }
        } finally {
            writer.cancel(true);
        }
    }

    private void writeFrames(DataOutputStream out, ArrayBlockingQueue<Boolean> replies, int delayMs, int mbps) {
        byte[] fullFrame = new byte[WIDTH * HEIGHT * 2], patch = new byte[PATCH_W * PATCH_H * 2];
        try {
            for (int n = 0; !stopped; n++) {
                boolean incremental = replies.take();
                int w = incremental ? PATCH_W : WIDTH, h = incremental ? PATCH_H : HEIGHT;
                byte[] raw = incremental ? patch : fullFrame;
                java.util.Arrays.fill(raw, (byte) n);
                if (delayMs > 0) Thread.sleep(delayMs);
                if (incremental && staticDesktop()) {
                    out.writeInt(0);
                    if (measuring()) bytesToClient.addAndGet(4);
                    continue;
                }
                out.writeInt(1);
                out.writeShort(incremental ? n % (WIDTH - w) : 0);
                out.writeShort(incremental ? n % (HEIGHT - h) : 0);
                out.writeShort(w); out.writeShort(h); out.writeInt(0);
                if (measuring()) bytesToClient.addAndGet(16);
                for (int offset = 0; offset < raw.length; offset += 2048) {
                    int bytes = Math.min(2048, raw.length - offset);
                    if (mbps > 0) TimeUnit.NANOSECONDS.sleep(bytes * 8000L / mbps);
                    out.write(raw, offset, bytes);
                    if (measuring()) bytesToClient.addAndGet(bytes);
                }
                if (measuring()) pixelMessages.incrementAndGet();
            }
        } catch (InterruptedException cancelled) {
            Thread.currentThread().interrupt();
        } catch (IOException bad) {
            if (!stopped) error.compareAndSet(null, bad);
        }
    }

    private boolean staticDesktop() {
        if (profile.equals("static")) return true;
        return profile.equals("mixed")
                && TimeUnit.NANOSECONDS.toSeconds(System.nanoTime() - start) % 120 >= 60;
    }

    private boolean measuring() {
        long now = System.nanoTime();
        return now >= start && now < end;
    }
}
