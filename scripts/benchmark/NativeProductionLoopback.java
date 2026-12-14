import io.github.externalvnc.common.AuthMode;
import io.github.externalvnc.common.BusinessException;
import io.github.externalvnc.common.DesktopEvents;
import io.github.externalvnc.common.EncodingMode;
import io.github.externalvnc.common.FrameDelivery;
import io.github.externalvnc.common.FramePipelineProgress;
import io.github.externalvnc.common.LogLevel;
import io.github.externalvnc.common.OperationIdentity;
import io.github.externalvnc.common.SessionMetrics;
import io.github.externalvnc.repo.manager.rfb.FramebufferState;
import io.github.externalvnc.repo.manager.rfb.RfbClient;
import io.github.externalvnc.repo.manager.rfb.codec.*;
import io.github.externalvnc.repo.manager.rfb.codec.ard.ArdThousandsDecoder;
import io.github.externalvnc.repo.manager.rfb.codec.ard.mvs.ArdMvsDecoder;
import java.io.*;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import java.util.Random;
import java.util.Set;
import java.util.HashSet;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;
import java.util.function.LongSupplier;
import java.util.zip.Deflater;

/** Production RFB transport, not a direct call to NativeWireSession. All captures are real JNI leases. */
public final class NativeProductionLoopback {
    private static final int W = 32, H = 16;
    private static final OperationIdentity.SessionIdentity ID = new OperationIdentity.SessionIdentity(11, 12);
    private record Rect(int encoding, int x, int y, int w, int h, byte[] bytes) {}
    private static Rect rect(int id, int x, int y, int w, int h, byte[] bytes) {
        return new Rect(id, x, y, w, h, bytes);
    }
    private static void require(boolean value, String why) {
        if (!value) throw new AssertionError(why);
    }
    private static void await(BooleanSupplier predicate, String why) throws Exception {
        long until = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (!predicate.getAsBoolean() && System.nanoTime() < until) Thread.sleep(2);
        require(predicate.getAsBoolean(), why);
    }
    private static byte[] random(int count, int seed) {
        byte[] data = new byte[count]; new Random(seed).nextBytes(data); return data;
    }
    private static byte[] framed(byte[] payload) throws IOException {
        var out = new ByteArrayOutputStream();
        try (var data = new DataOutputStream(out)) { data.writeInt(payload.length); data.write(payload); }
        return out.toByteArray();
    }
    private static byte[] compress(Deflater compressor, byte[] payload) throws IOException {
        compressor.setInput(payload);
        var out = new ByteArrayOutputStream();
        byte[] chunk = new byte[256];
        int n;
        do { n = compressor.deflate(chunk, 0, chunk.length, Deflater.SYNC_FLUSH); out.write(chunk, 0, n); }
        while (n == chunk.length);
        require(compressor.needsInput(), "deflater input left");
        return framed(out.toByteArray());
    }
    private static byte[] zrle(PixelFormat format, int seed) {
        byte[] bytes = new byte[format.cpixelBytes() + 1];
        bytes[0] = 1; // solid tile
        System.arraycopy(random(format.cpixelBytes(), seed), 0, bytes, 1, format.cpixelBytes());
        return bytes;
    }
    private static byte[] packet(String hex) throws IOException { return framed(HexFormat.of().parseHex(hex)); }
    private static void handshake(DataInputStream in, DataOutputStream out, PixelFormat format) throws Exception {
        handshake(in, out, format, W, H);
    }
    private static void handshake(DataInputStream in, DataOutputStream out, PixelFormat format,
                                  int width, int height) throws Exception {
        serverInit(in, out, width, height);
        require(in.readUnsignedByte() == 0, "SetPixelFormat"); in.skipNBytes(3);
        require(in.readUnsignedByte() == format.bitsPerPixel(), "negotiated format"); in.skipNBytes(15);
        require(in.readUnsignedByte() == 2, "SetEncodings"); in.readUnsignedByte();
        int count = in.readUnsignedShort(); Set<Integer> encodings = new HashSet<>();
        for (int i = 0; i < count; i++) encodings.add(in.readInt());
        require(encodings.containsAll(List.of(EncodingId.RAW, EncodingId.ZLIB, EncodingId.ZRLE,
                EncodingId.COPY_RECT, EncodingId.ARD_MVS, EncodingId.ARD_THOUSANDS)), "six advertised encodings");
        require(in.readUnsignedByte() == 3 && in.readUnsignedByte() == 0, "initial full request"); in.skipNBytes(8);
        require(in.readUnsignedByte() == 9, "Apple AutoFB"); in.skipNBytes(15);
    }
    private static void serverInit(DataInputStream in, DataOutputStream out) throws Exception {
        serverInit(in, out, W, H);
    }
    private static void serverInit(DataInputStream in, DataOutputStream out, int width, int height) throws Exception {
        out.writeBytes("RFB 003.889\n"); out.flush(); in.skipNBytes(12);
        out.writeByte(1); out.writeByte(1); out.flush();
        require(in.readUnsignedByte() == 1, "None authentication");
        out.writeInt(0); out.flush(); require(in.readUnsignedByte() == 1, "shared session");
        out.writeShort(width); out.writeShort(height); out.write(new byte[16]);
        out.writeInt(6); out.writeBytes("native"); out.flush();
    }
    private static final class Events implements DesktopEvents {
        final boolean nativeCapable;
        Events() { this(true); }
        Events(boolean nativeCapable) { this(nativeCapable, System::nanoTime); }
        Events(boolean nativeCapable, LongSupplier clock) {
            this.nativeCapable = nativeCapable;
            pipeline = new FramePipelineProgress(ID.transportEpoch(), clock);
        }
        final FramePipelineProgress pipeline;
        final SessionMetrics metrics = new SessionMetrics(System::nanoTime);
        final AtomicReference<BusinessException> error = new AtomicReference<>();
        final java.util.concurrent.atomic.AtomicInteger frameWakes = new java.util.concurrent.atomic.AtomicInteger();
        final CopyOnWriteArrayList<String> logs = new CopyOnWriteArrayList<>();
        @Override public boolean usesNativeFrameDelivery() { return nativeCapable; }
        @Override public boolean usesFrameCapture() { return true; }
        @Override public OperationIdentity.SessionIdentity sessionIdentity() { return ID; }
        @Override public FramePipelineProgress pipelineProgress() { return pipeline; }
        @Override public SessionMetrics metrics() { return metrics; }
        @Override public void onConnected(String name, int w, int h) { }
        @Override public void onFrameAvailable(long generation, boolean priority) { frameWakes.incrementAndGet(); }
        @Override public void onFrame(int w, int h, int[] pixels) { throw new AssertionError("legacy pixel delivery"); }
        @Override public void onError(BusinessException problem) { error.set(problem); }
        @Override public void onDisconnected() { }
        @Override public void onDiagnostic(LogLevel level, String message) { logs.add(message); }
        void committed(long generation, long sequence) throws Exception {
            await(() -> pipeline.snapshot().generation() == generation
                    && pipeline.snapshot().latestValidFrameSequence() >= sequence || error.get() != null,
                    "trusted commit timeout " + generation + "/" + sequence);
            require(error.get() == null, "transport failed " + error.get());
        }
    }
    private static final class Reference implements AutoCloseable {
        final FramebufferState frame = new FramebufferState();
        final EncodingRegistry codecs = new EncodingRegistry();
        final DecodeContext context;
        Reference(PixelFormat format) throws Exception {
            frame.resize(W, H);
            codecs.register(new RawDecoder()); codecs.register(new ZlibDecoder(n -> false));
            codecs.register(new ZrleDecoder()); codecs.register(new CopyRectDecoder());
            codecs.register(new ArdThousandsDecoder()); codecs.register(new ArdMvsDecoder());
            context = new DecodeContext(format, frame, System::nanoTime, true);
        }
        void decode(Rect r) throws Exception {
            if (r.encoding == EncodingId.DESKTOP_SIZE) {
                frame.resize(r.w, r.h); codecs.onResize(r.w, r.h); codecs.onLayoutChanged(frame.generation()); return;
            }
            try (var input = new DataInputStream(new ByteArrayInputStream(r.bytes))) {
                codecs.find(r.encoding).decode(input, new RectangleHeader(r.x, r.y, r.w, r.h, r.encoding), context);
                require(input.available() == 0, "reference left payload");
            }
        }
        @Override public void close() { codecs.close(); }
    }
    @FunctionalInterface
    private interface BeforePayload { void await() throws Exception; }

    private static void send(DataOutputStream out, Reference reference, Rect... rects) throws Exception {
        send(out, reference, null, rects);
    }

    private static void send(DataOutputStream out, Reference reference, BeforePayload firstPayload,
                             Rect... rects) throws Exception {
        out.writeByte(0); out.writeByte(0); out.writeShort(rects.length);
        for (Rect r : rects) {
            out.writeShort(r.x); out.writeShort(r.y); out.writeShort(r.w); out.writeShort(r.h);
            out.writeInt(r.encoding);
            if (firstPayload != null) {
                out.flush();
                firstPayload.await();
                firstPayload = null;
            }
            out.write(r.bytes);
            if (reference != null) reference.decode(r);
        }
        out.flush();
    }
    private static FrameDelivery acquire(RfbClient client, long generation, long output, boolean baseline) {
        var delivery = client.captureDelivery(ID, generation, output, baseline);
        require(delivery != null && delivery.nativePixels() && delivery.javaCapture() == null,
                "Native required; no fallback or Java pixel array");
        require(delivery.metadata().transportEpoch() == ID.transportEpoch()
                && delivery.metadata().frameGeneration() == generation
                && delivery.metadata().framebufferCompleteTrusted(), "trusted identity");
        return delivery;
    }
    private static void apply(FrameDelivery delivery, ByteBuffer output, int[] expected) {
        try (delivery) {
            require(delivery.applyNative(output, delivery.width() * 4) >= 0, "native apply");
            var actual = output.asIntBuffer();
            require(actual.remaining() == expected.length, "output geometry");
            for (int i = 0; i < expected.length; i++)
                require(actual.get(i) == expected[i], "pixel mismatch at " + i);
            delivery.finish(true);
        }
    }
    private static void test(PixelFormat format) throws Exception {
        Events events = new Events();
        Deflater zlib = new Deflater(), zrle = new Deflater(), thousands = new Deflater();
        ExecutorService reader = Executors.newSingleThreadExecutor();
        try (var server = new ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"));
             var client = new RfbClient("127.0.0.1", server.getLocalPort(), "", "", AuthMode.AUTO, events);
             var reference = new Reference(format)) {
            client.setFastColor(format.isRgb565Le()); client.setEncodingMode(EncodingMode.ARD_MVS_PREFERRED);
            server.setSoTimeout(8000);
            Future<?> running = reader.submit(client::runBlocking);
            try (var peer = server.accept()) {
                peer.setSoTimeout(8000); peer.setTcpNoDelay(true);
                var input = new DataInputStream(peer.getInputStream());
                var output = new DataOutputStream(peer.getOutputStream());
                handshake(input, output, format);
                int bpp = format.bytesPerPixel();
                long prior = events.pipeline.snapshot().lastFramebufferUpdateNs();
                send(output, reference, rect(EncodingId.RAW, 0, 0, W, 8, random(W*8*bpp, 1)));
                await(() -> events.pipeline.snapshot().lastFramebufferUpdateNs() > prior, "partial message");
                require(client.captureDelivery(ID, 1, 1, true) == null, "partial seed escaped");
                send(output, reference, rect(EncodingId.ZLIB, 0, 8, W, 8, compress(zlib, random(W*8*bpp, 2))));
                events.committed(1, 2);
                var surface = ByteBuffer.allocateDirect(W*H*4).order(ByteOrder.nativeOrder());
                apply(acquire(client, 1, 1, true), surface, reference.frame.pixels());
                send(output, reference, () -> {
                    await(() -> {
                        var rectangle = events.pipeline.snapshot().rectangle();
                        return rectangle.active() && rectangle.encodingId() == EncodingId.RAW
                                && rectangle.payloadCompletedNs() == 0;
                    }, "reader did not reach fragmented payload");
                    TimeUnit.MILLISECONDS.sleep(150); // Simulate a gap after the rectangle header.
                },
                        rect(EncodingId.RAW, 0, 0, 4, 4, random(16*bpp, 3)),
                        rect(EncodingId.ZLIB, 0, 8, W, 8, compress(zlib, random(W*8*bpp, 4))),
                        rect(EncodingId.ZRLE, 0, 0, 8, 8, compress(zrle, zrle(format, 5))),
                        rect(EncodingId.ARD_THOUSANDS, 0, 0, 8, 8, compress(thousands, random(8*8*2, 6))),
                        rect(EncodingId.COPY_RECT, 8, 0, 8, 8, new byte[]{0,0,0,0}),
                        rect(EncodingId.ARD_MVS, 0, 0, W, H,
                                packet("000f0600000c0413425536803214b6ab30cfc15664810dc630f09966e71812b964ccb3da27499a89b4")));
                events.committed(1, 3);
                long receive = events.metrics.timings().snapshot(false).payloadP95Ms();
                long decode = events.metrics.snapshot(false).decodeP95Ms();
                require(receive >= 125 && decode >= 0 && receive - decode >= 100,
                        "payload wait must not appear in frame decode timing: read=" + receive + " decode=" + decode);
                byte[] quant = new byte[129]; Arrays.fill(quant, (byte)1); quant[0] = 2;
                send(output, reference, rect(EncodingId.ARD_MVS, 0, 0, 0, 0, framed(quant)));
                events.committed(1, 4);
                try (var held = acquire(client, 1, 1, false)) {
                    require(held.metadata().frameSequence() == 4 && held.metadata().pixelUpdateObserved()
                            && held.metadata().decodedAtNs() > 0, "state-only commit lost unacknowledged pixel evidence");
                    int[] previous = reference.frame.pixels().clone();
                    send(output, reference, rect(EncodingId.ARD_MVS, 0, 0, W, H,
                            packet("01141400050d6008b38aff97a474c4f092d4d36bb398")));
                    events.committed(1, 5);
                    require(client.captureDelivery(ID, 1, 1, false) == null, "multiple leases");
                    apply(held, surface, previous);
                }
                // Invalid output must release the in-flight lease without acknowledging damage.
                try (var rejected = acquire(client, 1, 1, false)) {
                    require(rejected.applyNative(ByteBuffer.allocate(4), W * 4) < 0, "invalid output accepted");
                    rejected.finish(true);
                }
                try (var retry = acquire(client, 1, 1, false)) {
                    require(retry.metadata().pixelUpdateObserved(), "failed apply consumed pending pixel evidence");
                    apply(retry, surface, reference.frame.pixels());
                }
                require(client.captureDelivery(ID, 1, 1, false) == null, "already applied version replayed");
                // Rejected snapshot delivery must clear the stale snapshot and wake cleanly so
                // subsequent output frames are never livelocked by a stale snapshotIdentity.
                var staleSnapshot = OperationIdentity.of(ID.logicalSessionId(), ID.transportEpoch(),
                        1, 0, 1, 77, OperationIdentity.OperationType.LOCAL_SNAPSHOT);
                require(client.requestLocalFrameSnapshot(staleSnapshot), "request stale snapshot");
                int wakesBefore = events.frameWakes.get();
                try (var rejectedSnap = acquire(client, 1, 2, false)) {
                    require(staleSnapshot.equals(rejectedSnap.metadata().snapshotIdentity()),
                            "first delivery carries requested snapshot identity");
                    rejectedSnap.finish(false);
                }
                require(events.frameWakes.get() > wakesBefore, "cleared snapshot wakes clean baseline");
                try (var cleanBaseline = acquire(client, 1, 2, false)) {
                    require(cleanBaseline.metadata().snapshotIdentity() == null,
                            "rejected snapshot must not poison subsequent delivery");
                    apply(cleanBaseline, surface, reference.frame.pixels());
                }
                require(client.captureDelivery(ID, 1, 2, false) == null, "clean baseline already applied");
                // Mid-update resize discards old private writes, preserves all three persistent streams.
                send(output, reference, rect(EncodingId.RAW, 0, 0, 1, 1, random(bpp, 7)),
                        rect(EncodingId.DESKTOP_SIZE, 0, 0, 16, 16, new byte[0]),
                        rect(EncodingId.ZLIB, 0, 0, 16, 16, compress(zlib, random(16*16*bpp, 8))),
                        rect(EncodingId.ZRLE, 0, 0, 8, 8, compress(zrle, zrle(format, 9))),
                        rect(EncodingId.ARD_THOUSANDS, 8, 0, 8, 8, compress(thousands, random(8*8*2, 10))));
                events.committed(2, 1);
                require(client.captureDelivery(ID, 1, 1, false) == null, "stale geometry accepted");
                var resized = ByteBuffer.allocateDirect(16*16*4).order(ByteOrder.nativeOrder());
                apply(acquire(client, 2, 2, true), resized, reference.frame.pixels());
                // Rebind uses a complete apply, with no new pixel evidence.
                try (var rebound = acquire(client, 2, 3, true)) {
                    require(!rebound.metadata().pixelUpdateObserved(), "rebind falsely reports pixels");
                    apply(rebound, resized, reference.frame.pixels());
                }
                // Final malformed rectangle must not replace last trusted version.
                try (var trusted = acquire(client, 2, 4, true)) {
                    long beforeFailure = trusted.metadata().frameSequence();
                    send(output, null, rect(EncodingId.RAW, 0, 0, 1, 1, random(bpp, 11)),
                            rect(EncodingId.RAW, 16, 0, 1, 1, random(bpp, 12)));
                    await(() -> events.error.get() != null, "invalid rectangle accepted");
                    running.get(5, TimeUnit.SECONDS);
                    require(events.pipeline.snapshot().latestValidFrameSequence() == beforeFailure, "failed update published");
                    apply(trusted, resized, reference.frame.pixels());
                }
                require(events.logs.stream().anyMatch(l -> l.contains("pixelBackend=NATIVE policy=NATIVE_REQUIRED")
                        && l.contains("storePolicy="+System.getProperty("externalvnc.nativeStore"))
                        && l.contains("codecPolicy="+System.getProperty("externalvnc.nativeCodec"))), "no native store/codec selection evidence");
                require(events.logs.stream().anyMatch(l -> l.contains("nativeTransactions=")
                        && l.contains("javaCanonicalBytes=0") && l.contains("legacyCaptureAttempts=0")), "no native resource evidence");
            }
        } finally {
            zlib.end(); zrle.end(); thousands.end(); reader.shutdownNow();
            require(reader.awaitTermination(5, TimeUnit.SECONDS), "reader leak");
        }
        System.out.println("PASS production RfbClient NATIVE_REQUIRED " + format.label()
                + ": six encodings, private coverage, held lease, state-only evidence, persistent resize, stale generation, failed update");
    }
    private static void rejected() throws Exception {
        Events events = new Events(false);
        ExecutorService reader = Executors.newSingleThreadExecutor();
        try (var server = new ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"));
             var client = new RfbClient("127.0.0.1", server.getLocalPort(), "", "", AuthMode.AUTO, events)) {
            server.setSoTimeout(8000);
            var running = reader.submit(client::runBlocking);
            try (var peer = server.accept()) {
                peer.setSoTimeout(8000);
                var input = new DataInputStream(peer.getInputStream());
                serverInit(input, new DataOutputStream(peer.getOutputStream()));
                require(input.read() == -1, "NATIVE_REQUIRED silently negotiated Java");
                running.get(5, TimeUnit.SECONDS);
                require(events.error.get() != null && events.logs.stream().anyMatch(l -> l.contains("output-not-native-capable")),
                        "missing explicit admission rejection");
            }
        } finally {
            reader.shutdownNow();
            require(reader.awaitTermination(5, TimeUnit.SECONDS), "rejected reader leak");
        }
        System.out.println("PASS NATIVE_REQUIRED fails before pixel negotiation for unsupported output");
    }

    private static void referenceBackend() throws Exception {
        System.setProperty("externalvnc.pixelBackend", "JAVA_REFERENCE");
        Events events = new Events();
        ExecutorService reader = Executors.newSingleThreadExecutor();
        try (var server = new ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"));
             var client = new RfbClient("127.0.0.1", server.getLocalPort(), "", "", AuthMode.AUTO, events);
             var reference = new Reference(PixelFormat.RGB565_LE)) {
            client.setFastColor(true); client.setEncodingMode(EncodingMode.ARD_MVS_PREFERRED);
            server.setSoTimeout(8000);
            var running = reader.submit(client::runBlocking);
            try (var peer = server.accept()) {
                peer.setSoTimeout(8000);
                var output = new DataOutputStream(peer.getOutputStream());
                handshake(new DataInputStream(peer.getInputStream()), output, PixelFormat.RGB565_LE);
                send(output, reference, rect(EncodingId.RAW, 0, 0, W, H, random(W*H*2, 20)));
                events.committed(1, 1);
                // The Java reference releases its reader lock before deferred capture.
                AtomicReference<FrameDelivery> captured = new AtomicReference<>();
                await(() -> {
                    if (captured.get() == null) captured.set(client.captureDelivery(ID, 1, 1, true));
                    return captured.get() != null;
                }, "Java capture timeout");
                try (var delivery = captured.get()) {
                    require(!delivery.nativePixels() && delivery.javaCapture() != null, "JAVA_REFERENCE selected Native");
                    require(Arrays.equals(delivery.javaCapture().pixels(), reference.frame.pixels()), "Java reference pixels");
                    delivery.finish(true);
                }
                client.close(); running.get(5, TimeUnit.SECONDS);
                require(events.error.get() == null, "Java reference transport failed");
            }
        } finally {
            reader.shutdownNow();
            require(reader.awaitTermination(5, TimeUnit.SECONDS), "reference reader leak");
        }
        System.out.println("PASS explicit JAVA_REFERENCE real socket and Java capture");
    }

    private static Rect solidBand(int width, int top, int rows, int color) {
        byte[] data = new byte[width * rows * 2];
        for (int i = 0; i < data.length; i += 2) {
            data[i] = (byte) color;
            data[i + 1] = (byte) (color >>> 8);
        }
        return rect(EncodingId.RAW, 0, top, width, rows, data);
    }

    private static void stripedPictures() throws Exception {
        final int w = 320, h = 256, half = h / 2;
        final int red = 0xffff0000, green = 0xff00ff00, blue = 0xff0000ff, magenta = 0xffff00ff;
        // Advance the publication clock under the real transport, not by
        // sleeping for an arbitrary amount on the test/runner scheduler.
        var clock = new AtomicLong(System.nanoTime());
        Events events = new Events(true, clock::get);
        ExecutorService reader = Executors.newSingleThreadExecutor();
        try (var server = new ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"));
             var client = new RfbClient("127.0.0.1", server.getLocalPort(), "", "", AuthMode.AUTO, events)) {
            client.setFastColor(true);
            client.setEncodingMode(EncodingMode.ARD_MVS_PREFERRED);
            server.setSoTimeout(8000);
            var running = reader.submit(client::runBlocking);
            try (var peer = server.accept()) {
                peer.setSoTimeout(8000);
                peer.setTcpNoDelay(true);
                var output = new DataOutputStream(peer.getOutputStream());
                handshake(new DataInputStream(peer.getInputStream()), output, PixelFormat.RGB565_LE, w, h);
                send(output, null, solidBand(w, 0, h, 0xf800));
                events.committed(1, 1);
                var pixels = ByteBuffer.allocateDirect(w * h * 4).order(ByteOrder.nativeOrder());
                applyStripes(client, pixels, true, red, red);
                // Unproven full-width top damage is valid on its own. An
                // eventual bottom in the same window proves a split picture.
                send(output, null, solidBand(w, 0, half, 0x07e0));
                events.committed(1, 2);
                applyStripes(client, pixels, false, green, red);
                send(output, null, solidBand(w, half, half, 0x07e0));
                events.committed(1, 3);
                applyStripes(client, pixels, false, green, green);

                // Same cadence: hold the top, then deliver exactly the
                // complete version after the in-window bottom arrives.
                clock.addAndGet(1_000_000);
                send(output, null, solidBand(w, 0, half, 0x001f));
                events.committed(1, 4);
                require(client.captureDelivery(ID, 1, 1, false) == null, "in-window learned top escaped gate");
                clock.addAndGet(1_000_000);
                send(output, null, solidBand(w, half, half, 0x001f));
                events.committed(1, 5);
                applyStripes(client, pixels, false, blue, blue);

                // No bottom for the next picture. A replacement top cannot
                // reset its first top's wait budget. A real timer wake at
                // expiry releases the latest protocol-valid snapshot.
                clock.addAndGet(1_000_000);
                send(output, null, solidBand(w, 0, half, 0xf800));
                events.committed(1, 6);
                require(client.captureDelivery(ID, 1, 1, false) == null, "qualified top did not hold");
                clock.addAndGet(10_000_000);
                send(output, null, solidBand(w, 0, half, 0xf81f));
                events.committed(1, 7);
                require(client.captureDelivery(ID, 1, 1, false) == null, "replacement top did not hold");
                int wakes = events.frameWakes.get();
                clock.addAndGet(7_000_000);
                await(() -> events.frameWakes.get() > wakes, "first-top deadline did not wake presenter");
                applyStripes(client, pixels, false, magenta, blue);

                // After a failed cadence, holding is not re-armed by a
                // standalone top. Pixel/lease correctness still applies.
                send(output, null, solidBand(w, 0, half, 0xf800));
                events.committed(1, 8);
                applyStripes(client, pixels, false, red, blue);
                client.close();
                running.get(5, TimeUnit.SECONDS);
                require(events.error.get() == null, "striped transport failed");
            }
        } finally {
            reader.shutdownNow();
            require(reader.awaitTermination(5, TimeUnit.SECONDS), "stripe reader leak");
        }
        System.out.println("PASS native frame stripes: observe, complete, fixed deadline, resume and exact pixels");
    }

    private static void applyStripes(RfbClient client, ByteBuffer pixels, boolean seed, int top, int bottom) {
        int[] expected = new int[pixels.capacity() / 4];
        Arrays.fill(expected, 0, expected.length / 2, top);
        Arrays.fill(expected, expected.length / 2, expected.length, bottom);
        apply(acquire(client, 1, 1, seed), pixels, expected);
    }

    public static void main(String[] args) throws Exception {
        long budget = 160L * 1024 * 1024;
        long system = NativeWireSession.requiredBytes(4740, 2160, 64, 64, 0);
        long appBuffer = NativeWireSession.requiredBytes(4740, 2160, 64, 64, 4740 * 4);
        require(system > 0 && system <= budget && appBuffer > budget, "observed combined geometry reservation");
        long candidate = NativeWireSession.requiredBytes(4740,2160,64,32,0,true);
        require(candidate > system && candidate <= budget, "incremental system-owned output reservation");
        require(NativeWireSession.requiredBytes(4740,2160,64,32,4740*4,true)>budget,"incremental app-owned rejection");
        System.out.println("PASS incremental 4740x2160 reservation bytes=" + candidate);
        System.out.println("PASS 4740x2160 bounded system-owned output reservation bytes=" + system
                + " appOwnedOutputWouldRequire=" + appBuffer);
        System.setProperty("externalvnc.pixelBackend", "NATIVE_REQUIRED");
        rejected();
        for(String codec:new String[]{"REFERENCE","TUNED_DIRECT","TUNED_HASHED"}){
            System.setProperty("externalvnc.nativeCodec", codec);
            System.setProperty("externalvnc.nativeStore", "INCREMENTAL_64X32");
            test(PixelFormat.RGB565_LE); test(PixelFormat.RGB888_LE);
            System.setProperty("externalvnc.nativeStore", "FULL_64X64");
            test(PixelFormat.RGB565_LE); test(PixelFormat.RGB888_LE);
        }
        System.setProperty("externalvnc.nativeStore", "INCREMENTAL_64X32");
        stripedPictures();
        referenceBackend();
    }
}
